package dev.burooj.cockpitradio.call

/**
 * Which of a bot's outstanding requests a line of Burooj's corrects, if any (T-313). A correction changes work that is
 * still going: the call stops that request's run and asks for fresh instructions ([Corrections]). A line that only
 * stops speech ("stop" over a reply, T-217) never comes here; nor does one that changes nothing that is outstanding.
 *
 * A correction starts with a marker, after any lead-in ("okay", "oh") or bot name ("Otto, actually ..."):
 *  - a strong one cancels a request or introduces replacement words: "scratch that", "cancel that", "never mind that",
 *    "forget it", "not that", "I meant", "make it", "change it", "no wait", "wait no";
 *  - a weak one ("actually", "no", "don't", "do not", "wait") as often starts a new request ("don't forget the milk",
 *    "actually, what time is it"), so it corrects only when what follows names an outstanding request by one of its
 *    words, or says "instead" or "the other".
 *
 * The request corrected is the latest outstanding one whose words it names, else the latest outstanding one. A bare
 * "no" or "wait" is an answer or a pause, never a correction. Provisional (T-313): a weak marker before a question
 * that shares a word with a running request ("no, when is the report due?") is taken as a correction of it.
 */
object CorrectionRules {
    // Match the original text before normalising values so playback keeps the same word offsets.
    private val WORD = Regex("[\\p{L}\\p{N}'’]+")
    private val LEAD_INS = setOf("okay", "ok", "oh", "um", "uh", "er", "erm", "hmm", "hey", "sorry", "please", "so", "well")
    private val CANCELS = listOf("scratch that", "cancel that", "cancel it", "never mind that", "forget that", "forget it")
    private val ENDINGS = listOf(
        "please", "thanks", "thank you", "thank you very much", "thanks a lot", "no worries",
        "never mind", "my mistake", "that's all", "it's fine",
    )
    private val PAUSES = listOf("no wait", "wait no")
    private val AFTER_PAUSE = CANCELS + listOf("cancel", "stop", "don't", "dont", "do not", "don't do that", "don't do it")
    private val STRONG = CANCELS + PAUSES + listOf("not that", "i meant", "i mean", "make it", "change it", "change that")
    private val WEAK = listOf("actually", "no", "don't", "dont", "do not", "wait")

    /** Words too common to name a request by. */
    private val SMALL = setOf(
        "the", "a", "an", "to", "of", "and", "or", "it", "that", "this", "for", "in", "on", "at", "me", "my", "is", "be",
        "do", "with", "your", "you", "i", "we", "us", "them", "then", "please", "just", "one", "what", "what's", "can",
        "could", "would", "will", "should", "now", "there", "here", "all", "some", "any", "not", "but", "so", "too",
    )

    private fun tokens(text: String): List<String> = WORD.findAll(text).map { it.value.lowercase().replace('’', '\'') }.toList()

    private fun List<String>.startsWith(phrase: List<String>) = size >= phrase.size && subList(0, phrase.size) == phrase

    /** [text]'s words without the lead-ins and bot names before them. */
    private fun said(text: String, names: List<String>): List<String> {
        val own = names.map(::tokens).filter { it.isNotEmpty() }.sortedByDescending { it.size }
        var words = tokens(text)
        while (words.isNotEmpty()) {
            val name = own.firstOrNull { words.startsWith(it) }
            words = when {
                name != null -> words.drop(name.size)
                words.first() in LEAD_INS -> words.drop(1)
                else -> break
            }
        }
        return words
    }

    // Exclude the address on either side of a marker when matching jobs.
    // Keep the caller’s literal words for addressing and delivery.
    private fun instructions(marker: String, rest: List<String>, names: List<String>): List<String> {
        if (marker !in CANCELS && marker !in PAUSES) return said(rest.joinToString(" "), names)
        val words = withoutPoliteness(rest, names)
        return if (marker in CANCELS && words.joinToString(" ") in CANCELS) emptyList() else words
    }

    private fun withoutPoliteness(rest: List<String>, names: List<String>): List<String> {
        val endings = (names + ENDINGS).map(::tokens).filter { it.isNotEmpty() }.sortedByDescending { it.size }
        var words = said(rest.joinToString(" "), names)
        while (true) {
            val tail = endings.firstOrNull { words.takeLast(it.size) == it } ?: break
            words = words.dropLast(tail.size)
        }
        return words
    }

    /** A name or an answer to a previous card is not a fresh request. */
    internal fun freshRequest(turn: JudgeQueue.Line, bot: CallBot, bots: List<CallBot>): Boolean {
        val text = turn.text
        if (AddressingRules.addressed(turn.addressingText, bot.id, bots).botId != bot.id || AsideGuard.bareName(text, bots) != null) return false
        val words = withoutPoliteness(tokens(text), listOf(bot.name, bot.id))
        return words.isNotEmpty() && YesOrNoRules.judge(words.joinToString(" ")) == JudgeAnswer.YesOrNo.Unclear
    }

    // Exact local instructions. Reserve even a late or unnamed attempt before any free-text card.
    internal enum class FollowUp(val phrase: String) {
        Use("I checked, use my correction"), Reset("I checked, start fresh");

        private val words = tokens(phrase)
        fun named(text: String, bot: CallBot) = tokens(text) == tokens(bot.name) + words
        fun begins(text: String, bot: CallBot) = (tokens(bot.name) + words).startsWith(tokens(text))
        fun matches(text: String) = tokens(text).takeLast(words.size) == words
    }

    internal fun followUp(text: String) = FollowUp.entries.firstOrNull { it.matches(text) }

    /** Splitting "Otto, stop, don't" from its continuation can turn a refusal into an instruction. */
    internal fun unfinishedNegation(text: String, names: List<String>): Boolean =
        when (said(text, names)) {
            listOf("don't"), listOf("dont"), listOf("do", "not") -> true
            else -> false
        }

    /** The marker [words] start with, and the words after it (lead-ins dropped), or null if none. */
    private fun marked(words: List<String>): Pair<String, List<String>>? {
        val marker = (STRONG + WEAK).map { it.split(' ') }.firstOrNull { words.startsWith(it) } ?: return null
        return marker.joinToString(" ") to words.drop(marker.size).dropWhile { it in LEAD_INS }
    }

    // The approval grammar also hears "cancel" as a no. After a pause it cancels work,
    // without answering a card. A bare yes or no remains ineligible for either action.
    private fun answerOnly(marker: String, request: String): Boolean =
        !(marker in PAUSES && request in AFTER_PAUSE) && YesOrNoRules.judge(request) != JudgeAnswer.YesOrNo.Unclear

    /** A completed pause needs actual instructions. It cannot answer a card or become a new turn. */
    internal fun incompleteChange(text: String, names: List<String>): Boolean {
        val (marker, rest) = marked(said(text, names)) ?: return false
        if (marker !in STRONG || marker in CANCELS) return false
        val request = if (marker in PAUSES) instructions(marker, rest, names).joinToString(" ")
            else said(rest.joinToString(" "), names).joinToString(" ")
        return request.isEmpty() || (marker in PAUSES && answerOnly(marker, request))
    }

    /** During playback even "no wait, stop" identifies no job. Use the same speech tails
     *  as the interruption itself, so "stop talking" and "stop the timer" stay distinct. */
    internal fun stopsPlaybackOnly(text: String, names: List<String>): Boolean {
        val words = said(text, names)
        val pause = marked(words)?.takeIf { it.first in PAUSES }
        val rest = withoutPoliteness(pause?.second ?: words, names)
        return rest.firstOrNull() == "stop" && InterruptionRules.withoutStop(rest.joinToString(" ")).isEmpty()
    }

    /** A cancellation can overlap the stop grammar. Parse the original before losing "that"
     *  from "never mind that". Preserve the literal continuation. */
    internal data class Playback(val marker: String?, val words: String)

    internal fun playbackChange(text: String, names: List<String>, stripped: String): Playback? {
        val words = said(text, names)
        val (marker, _) = marked(words) ?: return null
        if (marker !in STRONG) return null
        // Keep a cancellation intact even when stripping the stop would leave a polite ending.
        val only = cancelOnly(text, names)
        if (marker !in CANCELS && !only) return Playback(marker, stripped)
        val count = if (only) words.size else words.size - marker.split(' ').size
        val first = WORD.findAll(text).toList().takeLast(count).first()
        return Playback(marker.takeUnless { only }, text.substring(first.range.first))
    }

    // Playback consumes "wait" but leaves "no". Look past it for an address and a job, keeping
    // the actual words in the request: "wait, no more email" must never become "more email".
    private val leadingNo = Regex("""^no(?:[\s,.;:!?-]+|$)""", RegexOption.IGNORE_CASE)
    internal fun afterMarker(marker: String?, text: String): String =
        if (marker == "wait no") text.replaceFirst(leadingNo, "") else text

    /** A name after the stop belongs to addressing. Matching it could pick any of that bot's jobs. */
    internal fun playbackRequest(marker: String, text: String, names: List<String>): String? {
        val words = said(afterMarker(marker, text), names)
        val rest = instructions(marker, words, names).joinToString(" ")
        if (rest.isEmpty()) return marker.takeIf { it in CANCELS }
        if (answerOnly(marker, rest)) return null
        return "$marker, $rest"
    }

    /** The index in [outstanding] (a bot's requests still going, oldest first, as said) of the one [text] corrects. */
    fun target(text: String, outstanding: List<String>, names: List<String>): Int? {
        if (outstanding.isEmpty()) return null
        val (marker, after) = marked(said(text, names)) ?: return null
        val rest = instructions(marker, after, names)
        val strong = marker in STRONG
        if (rest.isEmpty() && marker !in CANCELS) return null
        if (marker in PAUSES && rest.joinToString(" ") in AFTER_PAUSE) return outstanding.lastIndex
        // “Instead” points back, but two replacements can both contain it. It cannot name a job.
        val content = rest.filter { it.length >= 3 && it !in SMALL && it != "instead" }.toSet()
        val named = outstanding.indices.filter { i -> said(outstanding[i], names).any { it in content } }
        if (named.isNotEmpty()) return named.last()
        val pointsBack = "instead" in rest || rest.windowed(2).any { it == listOf("the", "other") }
        return if (strong || pointsBack) outstanding.lastIndex else null
    }

    /** Whether [text] only cancels ("scratch that"), asking for nothing in its place. */
    fun cancelOnly(text: String, names: List<String>): Boolean {
        val (marker, rest) = marked(said(text, names)) ?: return false
        val request = instructions(marker, rest, names)
        return (marker in CANCELS && request.isEmpty()) || (marker in PAUSES && request.joinToString(" ") in AFTER_PAUSE)
    }
}
