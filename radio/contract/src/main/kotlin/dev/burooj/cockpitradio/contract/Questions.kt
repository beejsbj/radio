package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place anything asks him something: a tool's "shall I send it?" and a bot's own questions alike. The screen,
 * the voice and a notification all show [current] and answer it here.
 *
 * One question is asked at a time, so a spoken "yes" can only be about one thing. The newest goes first, so a bot left
 * waiting can't block what he's doing now; the older one comes back after it. This is the real implementation, and there
 * is no fake: use it in tests too.
 */
@Singleton
class Questions
    @Inject
    constructor() {
        private class Waiting(
            val question: Question,
        ) {
            val answer = CompletableDeferred<Answer>()
        }

        private val waiting = ArrayList<Waiting>()
        private val open = MutableStateFlow<Question?>(null)

        /** The question being asked right now. */
        val current: StateFlow<Question?> = open.asStateFlow()

        /**
         * Asks, and waits for the answer. Cancelling the caller withdraws the question. If what is being asked about
         * changes, cancel and ask again: the new question has a new ID, so a yes to the old one does nothing.
         *
         * With no [options], the answer is free text.
         *
         * @param freeText his own words are accepted besides the options.
         * @param secret the answer is a password or code: typed only, never spoken, shown or logged.
         * @param aloud what to say instead of [text] where others can hear it, when [text] is private.
         */
        suspend fun ask(
            text: String,
            options: List<Option> = emptyList(),
            freeText: Boolean = options.isEmpty(),
            secret: Boolean = false,
            aloud: String? = null,
        ): Answer {
            val asked = Waiting(Question(UUID.randomUUID().toString(), text, options, freeText, secret, aloud))
            change { waiting += asked }
            try {
                return asked.answer.await()
            } finally {
                change { waiting -= asked }
            }
        }

        /** Asks for a yes or a no. */
        suspend fun confirm(
            text: String,
            aloud: String? = null,
        ): Boolean = ask(text, listOf(Option.YES, Option.NO), aloud = aloud) == Answer.Picked(Option.YES.id)

        /**
         * Answers the question [questionId]. False, and nothing happens, when it isn't the current one any more, was
         * already answered, or doesn't take this answer.
         *
         * For a spoken answer, pass the ID that was current when he started speaking, not when his words arrived.
         */
        fun answer(
            questionId: String,
            answer: Answer,
        ): Boolean =
            change {
                val asked = waiting.lastOrNull()
                if (asked == null || asked.question.id != questionId || !asked.question.takes(answer)) return false
                waiting -= asked
                asked.answer.complete(answer)
            }

        private inline fun <T> change(block: () -> T): T =
            synchronized(waiting) { block().also { open.value = waiting.lastOrNull()?.question } }
    }

/** One asking. Made only by [Questions.ask]; asking the same thing again makes a new one with a new [id]. */
@ConsistentCopyVisibility
data class Question internal constructor(
    val id: String,
    val text: String,
    val options: List<Option>,
    val freeText: Boolean,
    val secret: Boolean,
    /** What to say instead of [text] where others can hear it. Null when [text] isn't private. */
    val aloud: String? = null,
) {
    internal fun takes(answer: Answer): Boolean =
        when (answer) {
            is Answer.Picked -> options.any { it.id == answer.optionId }
            is Answer.Text -> freeText
        }
}

/** @property id what the asker gets back, such as Hermes's "once". */
data class Option(
    val id: String,
    val label: String,
) {
    companion object {
        val YES = Option("yes", "Yes")
        val NO = Option("no", "No")
    }
}

/** True when this is [option], [guessed][Answer.Picked.guessed] or not. */
fun Answer.picks(option: String): Boolean = this is Answer.Picked && optionId == option

sealed interface Answer {
    /**
     * @property guessed a model read it out of what he said. That is good enough to go on with, but it isn't his yes to
     * something that needs one.
     */
    data class Picked(
        val optionId: String,
        val guessed: Boolean = false,
    ) : Answer

    data class Text(
        val text: String,
    ) : Answer {
        /** Leaves the words out, because they may be a password. */
        override fun toString() = "Text(…)"
    }
}
