package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.LiveSpeaker
import dev.burooj.cockpitradio.backend.SseParser
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.SpokenApprovals
import dev.burooj.cockpitradio.conversation.Transcript

/** A bot's stream event as the call engine needs it, or null when the call has no use for it. */
fun ConversationEvent.toRunEvent(): RunEvent? = when (this) {
    // A damaged boundary can hide a conflicting owner. It is not a missed start.
    is ConversationEvent.TurnStarted -> turnId.takeIf { it.isNotBlank() }?.let {
        RunEvent.TurnStarted(botId, it, clientMessageId)
    } ?: RunEvent.ReplayGap(botId)
    is ConversationEvent.MessageDeleted -> RunEvent.MessageDeleted(botId, messageId)
    is ConversationEvent.BotText -> when {
        messageId.isBlank() -> null
        // A final replacement can contradict a draft by ID, even if it carries no
        // usable run. Neither unbound text nor conversation supplies report words.
        turnId == null || kind == LiveSpeaker.LiveVoice.wire ->
            if (complete) RunEvent.BotMessage(botId, null, messageId, "", true) else null
        turnId.isBlank() -> null
        else -> RunEvent.BotMessage(botId, turnId, messageId, Transcript.cleanStreamingText(text), complete, seq)
    }
    // A completion naming both ids can recover a missed start. Without a backend id it cannot
    // identify a run (a local refusal is the only completion the runtime sends with no turn id).
    is ConversationEvent.TurnCompleted -> turnId?.takeIf { it.isNotBlank() }?.let {
        RunEvent.TurnCompleted(botId, it, clientMessageId, outcome, verifiedResultSeq, seq)
    } ?: RunEvent.ReplayGap(botId)
    // A restarted backend lost the turn it was running; a fresh stream is no news.
    is ConversationEvent.StreamOpened -> when {
        restarted -> RunEvent.BackendRestarted(botId, replayGap)
        replayGap -> RunEvent.ReplayGap(botId)
        else -> null
    }
    // A call reads approvals and questions out, and answers them by voice (T-218). Hermes Agent's own prompt text
    // is never spoken: an approval is read from its command, as the bot that asked.
    is ConversationEvent.ApprovalRequested ->
        RunEvent.ApprovalRequested(botId, approvalId, SpokenApprovals.approvalWords(command, description), choices.map { it.choice }, turnId, clientMessageId)
    is ConversationEvent.QuestionAsked -> RunEvent.QuestionAsked(botId, questionId, text.trim(), choices, multiSelect, turnId, clientMessageId)
    is ConversationEvent.ApprovalResolved -> RunEvent.CardClosed(botId, approvalId, choice?.takeIf { outcome == "answered" })
    is ConversationEvent.QuestionAnswered -> RunEvent.CardClosed(botId, questionId, answer?.takeIf { outcome == "answered" })
    // Only the conversation screen needs a label. A label can contain a command or a private filename.
    is ConversationEvent.ToolStarted -> turnId?.takeIf { it.isNotBlank() }?.let { RunEvent.Tool(botId, it, "", false) }
    is ConversationEvent.ToolCompleted -> turnId?.takeIf { it.isNotBlank() }?.let { RunEvent.Tool(botId, it, "", true) }
    // Keep following the stream, but don't certify a draft across a correction or withdrawal
    // we couldn't read. A partial delta cannot replace completed words.
    is ConversationEvent.Unknown -> if (type.isBlank() || type == "unreadable" || SseParser.isEvidence(type))
        RunEvent.ReplayGap(botId) else null
    is ConversationEvent.UserMessage,
    is ConversationEvent.Working,
    -> null
}
