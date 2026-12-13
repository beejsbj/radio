package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor

/** [Notice] is the app speaking about the conversation itself, such as a turn that failed. */
enum class Author { Burooj, Bot, Notice }

enum class Delivery { Sending, Sent, Failed }

data class ChatMessage(
    val id: String,
    val author: Author,
    val text: String,
    /** True while the bot is still writing this message. */
    val streaming: Boolean = false,
    val delivery: Delivery = Delivery.Sent,
    /** Why a message was not sent, in plain words, when the backend refused it for good. */
    val problem: String? = null,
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
        val seen = copy(lastSeq = event.seq)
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
            is ConversationEvent.Unknown -> seen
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
