package dev.burooj.cockpitradio.backend

/** One event on a bot's stream, mapped from contract v0 by [ContractCodec]. */
sealed interface ConversationEvent {
    val seq: Long
    val botId: String

    /** A message Burooj sent (echoed by the backend, so every client sees it). */
    data class UserMessage(
        override val seq: Long,
        override val botId: String,
        val messageId: String,
        val clientMessageId: String?,
        val text: String,
    ) : ConversationEvent

    data class TurnStarted(
        override val seq: Long,
        override val botId: String,
        val turnId: String,
        val clientMessageId: String?,
    ) : ConversationEvent

    /** The bot's message [messageId] now reads [text] in full. [complete] once it won't change. */
    data class BotText(
        override val seq: Long,
        override val botId: String,
        val messageId: String,
        val turnId: String?,
        val text: String,
        val complete: Boolean,
    ) : ConversationEvent

    data class MessageDeleted(
        override val seq: Long,
        override val botId: String,
        val messageId: String,
    ) : ConversationEvent

    data class Working(
        override val seq: Long,
        override val botId: String,
        val working: Boolean,
    ) : ConversationEvent

    data class TurnCompleted(
        override val seq: Long,
        override val botId: String,
        val turnId: String?,
        val outcome: String,
    ) : ConversationEvent

    /**
     * Not a contract event: the backend accepted the stream. It comes first on every connection, so
     * a healthy stream with nothing to say still shows as connected. [restarted] means the backend
     * restarted since the cursor's epoch: its numbering began again, the stream replays from the
     * start ([seq] is 0), and a turn that was running then was lost. Otherwise [seq] is the cursor's.
     */
    data class StreamOpened(
        override val seq: Long,
        override val botId: String,
        val epoch: String?,
        val restarted: Boolean,
    ) : ConversationEvent

    /** A type this version of the app doesn't know. Ignored, as the contract asks. */
    data class Unknown(
        override val seq: Long,
        override val botId: String,
        val type: String,
    ) : ConversationEvent
}
