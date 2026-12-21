package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor

/** [Notice] is the app speaking about the conversation itself, such as a turn that failed. */
enum class Author { Burooj, Bot, Notice }

enum class Delivery { Sending, Sent, Failed }

/** What a row in the conversation is, beyond who wrote it. */
enum class MessageKind {
    /** Typed text, or a bot's reply. */
    Text,

    /** One of Burooj's turns in a call: the transcript of what he said (T-211). */
    VoiceTurn,

    /** A message Burooj recorded outside a call: the transcript of what he said, never the audio (T-224). */
    VoiceMessage,

    /** A bot's reply to a [VoiceMessage]: text on the screen, and spoken when Burooj hears replies (T-224). */
    VoiceReply,

    /** The "working" line: a tool the bot is using ([ChatMessage.streaming] while it runs). */
    Tool,

    /** The bot's run is waiting for Burooj to approve something. */
    Approval,

    /** The bot asked Burooj a question. */
    Question,
}

/** Where an approval or question card stands. */
enum class CardState {
    /** Waiting for a tap. */
    Open,

    /** Burooj tapped [Card.answer]; the outbox is delivering it. */
    Sending,

    /** The bot's run has the answer ([Card.answer], or null when it was answered elsewhere). */
    Answered,

    /** Nobody answered in time, or the run went away: a tap can't help any more. */
    Closed,

    /**
     * Hermes Agent wouldn't take Radio's answer ([Card.answer]) to this card: its gate refused who was
     * answering. The bot's run is still waiting, for an answer given where it was asked.
     */
    Refused,
}

/** An approval or question card: what it offers, and where it stands. */
data class Card(
    val choices: List<CardChoice>,
    val state: CardState = CardState.Open,
    /** The choice Burooj made (an approval's `once`, `deny`…, or a question's answer; a multi-select's, joined). */
    val answer: String? = null,
    /** An approval's command, shown whole. */
    val command: String? = null,
    /** A question that takes several of its choices in one answer. */
    val multiSelect: Boolean = false,
    /** A multi-select question's chosen answers, in the order they were offered. */
    val answers: List<String> = emptyList(),
)

/**
 * A file attached to a message (T-223). While the message is queued the phone holds it at [localPath];
 * once the backend has the message that copy is deleted, and the conversation shows it from the backend
 * by [remoteId] for as long as the backend keeps it.
 */
data class MessageAttachment(
    val name: String,
    val type: String,
    val size: Long,
    val remoteId: String? = null,
    val localPath: String? = null,
    /** Stable for this attachment of this message for as long as the app lives, whether it is a local file or the backend's. */
    val key: String = "",
) {
    val isImage: Boolean get() = type.startsWith("image/")
}

data class ChatMessage(
    val id: String,
    val author: Author,
    val text: String,
    /** True while the bot is still writing this message (or, for a tool line, while the tool runs). */
    val streaming: Boolean = false,
    val delivery: Delivery = Delivery.Sent,
    val kind: MessageKind = MessageKind.Text,
    /** Set for [MessageKind.Approval] and [MessageKind.Question]. */
    val card: Card? = null,
    /** Why a message was not sent, in plain words, when the backend refused it for good. */
    val problem: String? = null,
    /** What Burooj attached to this message (T-223). */
    val attachments: List<MessageAttachment> = emptyList(),
    /**
     * When it happened, ISO-8601, as the store keeps it (T-269): the backend's time, or the phone's until the
     * backend confirms a send. Empty when nobody said.
     */
    val at: String = "",
    /**
     * The turn this row belongs to: for Burooj's message, the turn the bot ran for it; for a turn's notice, that
     * turn. It lets a failed turn's Retry ask again the question that turn was for, and the work log fold a
     * turn's tools (T-269).
     */
    val turn: String? = null,
)

/**
 * One bot's conversation as the screen shows it, built only from what the app sent and what the
 * stream said. Pure: [apply] returns a new transcript.
 */
data class Transcript(
    val messages: List<ChatMessage> = emptyList(),
    val working: Boolean = false,
    val lastSeq: Long? = null,
    /** The backend epoch [lastSeq] counts in. */
    val epoch: String? = null,
) {
    /** Where this bot's stream resumes, or null before it has ever connected. */
    val cursor: StreamCursor? get() = lastSeq?.let { StreamCursor(epoch, it) }

    fun sending(clientMessageId: String, text: String): Transcript =
        copy(messages = messages + ChatMessage(clientMessageId, Author.Burooj, text, delivery = Delivery.Sending))

    fun sent(clientMessageId: String): Transcript = mark(clientMessageId, Delivery.Sent)

    fun failed(clientMessageId: String): Transcript = mark(clientMessageId, Delivery.Failed)

    fun apply(event: ConversationEvent): Transcript {
        if (event is ConversationEvent.StreamOpened) return opened(event)
        // Within one connection seq only grows; after a backend restart it starts again, and the
        // next reconnect must ask from there, so this is the last seq seen, not the largest.
        val seen = if (event.seq > 0) copy(lastSeq = event.seq) else this
        return when (event) {
            is ConversationEvent.UserMessage -> {
                val id = event.clientMessageId ?: event.messageId
                if (seen.messages.any { it.id == id }) seen.mark(id, Delivery.Sent)
                else seen.copy(messages = seen.messages + ChatMessage(id, Author.Burooj, event.text))
            }
            is ConversationEvent.BotText -> seen.upsertBot(event.messageId, cleanStreamingText(event.text), !event.complete)
            is ConversationEvent.MessageDeleted -> seen.copy(messages = seen.messages.filterNot { it.id == event.messageId })
            is ConversationEvent.Working -> seen.copy(working = event.working)
            is ConversationEvent.TurnStarted -> seen.copy(working = true)
            is ConversationEvent.TurnCompleted -> {
                val ended = seen.endTurn()
                when (event.outcome) {
                    "failure" -> ended.notice("turn:${event.turnId ?: event.seq}", "The turn failed.")
                    "cancelled" -> ended.notice("turn:${event.turnId ?: event.seq}", "The turn was cancelled.")
                    else -> ended
                }
            }
            is ConversationEvent.StreamOpened -> seen // handled above
            // The call screen's transcript has no cards or tool lines; the conversation store keeps those.
            else -> seen
        }
    }

    /**
     * The stream is open in [StreamOpened.epoch]. After a backend restart nothing will finish what
     * was in progress (the new process never heard of that turn), so the turn ends here and the
     * reply stays as far as it got, with a note saying so.
     */
    private fun opened(event: ConversationEvent.StreamOpened): Transcript {
        if (!event.restarted) return copy(epoch = event.epoch ?: epoch, lastSeq = lastSeq ?: event.seq)
        val inProgress = working || messages.any { it.streaming }
        val restarted = endTurn().copy(epoch = event.epoch, lastSeq = event.seq)
        return if (inProgress) restarted.notice("restart:${event.epoch}", "The backend restarted, so this reply was cut off.")
        else restarted
    }

    private fun endTurn(): Transcript =
        copy(working = false, messages = messages.map { if (it.author == Author.Bot) it.copy(streaming = false) else it })

    /** Adds a notice once: replaying the event that caused it changes nothing. */
    private fun notice(id: String, text: String): Transcript =
        if (messages.any { it.id == id }) this else copy(messages = messages + ChatMessage(id, Author.Notice, text))

    private fun upsertBot(id: String, text: String, streaming: Boolean): Transcript {
        val index = messages.indexOfFirst { it.id == id }
        val message = ChatMessage(id, Author.Bot, text, streaming = streaming)
        return if (index < 0) copy(messages = messages + message)
        else copy(messages = messages.toMutableList().also { it[index] = message })
    }

    private fun mark(id: String, delivery: Delivery) =
        copy(messages = messages.map { if (it.id == id && it.author == Author.Burooj) it.copy(delivery = delivery) else it })

    companion object {
        /** Hermes Agent's streaming cursor; the screen draws its own. */
        private const val CURSOR = "▉"

        fun cleanStreamingText(text: String): String = text.trimEnd().removeSuffix(CURSOR).trimEnd()
    }
}
