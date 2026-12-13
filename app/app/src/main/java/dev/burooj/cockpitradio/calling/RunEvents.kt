package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.conversation.Transcript

/** A bot's stream event as the call engine needs it, or null when the call has no use for it. */
fun ConversationEvent.toRunEvent(): RunEvent? = when (this) {
    is ConversationEvent.TurnStarted -> RunEvent.TurnStarted(botId, turnId, clientMessageId)
    is ConversationEvent.BotText ->
        RunEvent.BotMessage(botId, turnId, messageId, Transcript.cleanStreamingText(text), complete)
    is ConversationEvent.TurnCompleted -> RunEvent.TurnCompleted(botId, turnId, clientTurnId = null, outcome = outcome)
    // A restarted backend lost the turn it was running; a fresh stream is no news.
    is ConversationEvent.StreamOpened -> if (restarted) RunEvent.BackendRestarted(botId) else null
    is ConversationEvent.UserMessage,
    is ConversationEvent.MessageDeleted,
    is ConversationEvent.Working,
    is ConversationEvent.Unknown,
    // Tool lines and cards belong to the conversation screen (T-222); a call speaks its approvals.
    is ConversationEvent.ToolStarted,
    is ConversationEvent.ToolCompleted,
    is ConversationEvent.ApprovalRequested,
    is ConversationEvent.ApprovalResolved,
    is ConversationEvent.QuestionAsked,
    is ConversationEvent.QuestionAnswered,
    -> null
}
