package dev.burooj.cockpitradio.backend

/** One event on a bot's stream, mapped from contract v0 by [ContractCodec]. */
sealed interface ConversationEvent {
    val seq: Long
    val botId: String

    /** When the backend published the event (ISO 8601, UTC, milliseconds); empty if it didn't say. */
    val at: String

    /** A message Burooj sent (echoed by the backend, so every client sees it). [kind] is `text`, `voice_turn` or `voice_message`. */
    data class UserMessage(
        override val seq: Long,
        override val botId: String,
        val messageId: String,
        val clientMessageId: String?,
        val text: String,
        override val at: String = "",
        val kind: String = ContractCodec.TEXT,
        /** What Burooj attached (T-223). */
        val attachments: List<AttachmentInfo> = emptyList(),
    ) : ConversationEvent

    data class TurnStarted(
        override val seq: Long,
        override val botId: String,
        val turnId: String,
        val clientMessageId: String?,
        override val at: String = "",
    ) : ConversationEvent

    /**
     * The bot's message [messageId] now reads [text] in full. [complete] once it won't change. [kind] is
     * `voice_reply` when it answers a voice message (T-224), else `text`.
     */
    data class BotText(
        override val seq: Long,
        override val botId: String,
        val messageId: String,
        val turnId: String?,
        val text: String,
        val complete: Boolean,
        override val at: String = "",
        val kind: String = ContractCodec.TEXT,
    ) : ConversationEvent

    data class MessageDeleted(
        override val seq: Long,
        override val botId: String,
        val messageId: String,
        override val at: String = "",
    ) : ConversationEvent

    data class Working(
        override val seq: Long,
        override val botId: String,
        val working: Boolean,
        override val at: String = "",
    ) : ConversationEvent

    data class TurnCompleted(
        override val seq: Long,
        override val botId: String,
        val turnId: String?,
        val outcome: String,
        override val at: String = "",
        /** The message the turn was for, as the phone named it, when the backend says (contract v0). */
        val clientMessageId: String? = null,
        val verifiedResultSeq: Long? = null,
    ) : ConversationEvent

    /** The bot started a tool; [label] says what it is doing, written to follow its name ("is running ls…"). */
    data class ToolStarted(
        override val seq: Long,
        override val botId: String,
        val toolId: String,
        val turnId: String?,
        val label: String,
        override val at: String = "",
    ) : ConversationEvent

    /** The tool [toolId] finished. */
    data class ToolCompleted(
        override val seq: Long,
        override val botId: String,
        val toolId: String,
        val turnId: String?,
        override val at: String = "",
    ) : ConversationEvent

    /** The bot's run is waiting for Burooj to approve something, such as a command. [text] is Markdown. */
    data class ApprovalRequested(
        override val seq: Long,
        override val botId: String,
        val approvalId: String,
        val turnId: String?,
        val text: String,
        val command: String,
        val description: String,
        val choices: List<CardChoice>,
        override val at: String = "",
        val clientMessageId: String? = null,
    ) : ConversationEvent

    /** The approval closed: answered with [choice] (null when answered elsewhere), expired or withdrawn ([outcome]). */
    data class ApprovalResolved(
        override val seq: Long,
        override val botId: String,
        val approvalId: String,
        val choice: String?,
        val outcome: String,
        override val at: String = "",
    ) : ConversationEvent

    /** The bot asked Burooj a question. [choices] are its answers to tap; empty means "reply in words". */
    data class QuestionAsked(
        override val seq: Long,
        override val botId: String,
        val questionId: String,
        val turnId: String?,
        val text: String,
        val choices: List<String>,
        val multiSelect: Boolean,
        override val at: String = "",
        val clientMessageId: String? = null,
    ) : ConversationEvent

    /**
     * The question closed: answered with [answer], expired or withdrawn ([outcome]). A multi-select
     * question's answer also comes as [answers], one per choice ([answer] is then them joined).
     */
    data class QuestionAnswered(
        override val seq: Long,
        override val botId: String,
        val questionId: String,
        val answer: String?,
        val outcome: String,
        override val at: String = "",
        val answers: List<String>? = null,
    ) : ConversationEvent

    /**
     * Not a contract event: the backend accepted the stream. It comes first on every connection, so
     * a healthy stream with nothing to say still shows as connected. [restarted] means the backend
     * restarted since the cursor's epoch: its numbering began again, the stream replays from the
     * start ([seq] is 0), and a turn that was running then was lost. Otherwise [seq] is the
     * requested cursor or the live subscription's starting point. A live-only stream on an
     * older backend supplies neither, so [resumable] is false and the zero is a placeholder.
     */
    data class StreamOpened(
        override val seq: Long,
        override val botId: String,
        val epoch: String?,
        val restarted: Boolean,
        override val at: String = "",
        val resumable: Boolean = true,
        /** Events between the saved cursor and the retained suffix may be missing. */
        val replayGap: Boolean = false,
    ) : ConversationEvent

    /** An unknown type or unreadable frame. Zero signals damage without a usable cursor. */
    data class Unknown(
        override val seq: Long,
        override val botId: String,
        val type: String,
        override val at: String = "",
    ) : ConversationEvent
}

/** One answer an approval card offers: [choice] is what is sent back (`once`, `session`, `always`, `deny`), [label] what the button says. */
data class CardChoice(val choice: String, val label: String, val style: String = "")
