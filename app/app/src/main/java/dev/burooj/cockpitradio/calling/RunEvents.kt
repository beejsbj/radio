package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.LiveSpeaker
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.SpokenApprovals
import dev.burooj.cockpitradio.conversation.Transcript

/** A bot's stream event as the call engine needs it, or null when the call has no use for it. */
fun ConversationEvent.toRunEvent(): RunEvent? = when (this) {
    is ConversationEvent.TurnStarted -> turnId.takeIf { it.isNotBlank() }?.let { RunEvent.TurnStarted(botId, it, clientMessageId) }
    is ConversationEvent.MessageDeleted -> RunEvent.MessageDeleted(botId, messageId)
    is ConversationEvent.BotText -> turnId?.takeIf {
        it.isNotBlank() && messageId.isNotBlank() && kind != LiveSpeaker.LiveVoice.wire
    }?.let {
        RunEvent.BotMessage(botId, it, messageId, Transcript.cleanStreamingText(text), complete)
    }
    // A completion naming both ids can recover a missed start. Without a backend id it cannot
    // identify a run (a local refusal is the only completion the runtime sends with no turn id).
    is ConversationEvent.TurnCompleted -> turnId?.takeIf { it.isNotBlank() }?.let {
        RunEvent.TurnCompleted(botId, it, clientMessageId, outcome)
    }
    // A restarted backend lost the turn it was running; a fresh stream is no news.
    is ConversationEvent.StreamOpened -> when {
        restarted -> RunEvent.BackendRestarted(botId, replayGap)
        replayGap -> RunEvent.ReplayGap(botId)
        else -> null
    }
    // A call reads approvals and questions out, and answers them by voice (T-218). Hermes Agent's own prompt text
    // is never spoken: an approval is read from its command, as the bot that asked.
    is ConversationEvent.ApprovalRequested ->
        RunEvent.ApprovalRequested(botId, approvalId, SpokenApprovals.approvalWords(command, description), choices.map { it.choice })
    is ConversationEvent.QuestionAsked -> RunEvent.QuestionAsked(botId, questionId, text.trim(), choices, multiSelect)
    is ConversationEvent.ApprovalResolved -> RunEvent.CardClosed(botId, approvalId, choice?.takeIf { outcome == "answered" })
    is ConversationEvent.QuestionAnswered -> RunEvent.CardClosed(botId, questionId, answer?.takeIf { outcome == "answered" })
    // Only the conversation screen needs a label. A label can contain a command or a private filename.
    is ConversationEvent.ToolStarted -> turnId?.takeIf { it.isNotBlank() }?.let { RunEvent.Tool(botId, it, "", false) }
    is ConversationEvent.ToolCompleted -> turnId?.takeIf { it.isNotBlank() }?.let { RunEvent.Tool(botId, it, "", true) }
    // Keep following the stream, but don't certify a draft across a correction or withdrawal
    // we couldn't read. A partial delta cannot replace completed words.
    is ConversationEvent.Unknown -> when (type) {
        "message.completed", "message.deleted", "turn.completed", "unreadable", "" -> RunEvent.ReplayGap(botId)
        else -> null
    }
    is ConversationEvent.UserMessage,
    is ConversationEvent.Working,
    -> null
}
