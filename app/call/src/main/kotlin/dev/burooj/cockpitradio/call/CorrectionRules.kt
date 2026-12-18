package dev.burooj.cockpitradio.call

/**
 * Which of a bot's outstanding requests a line of Burooj's corrects, if any (T-313). A correction changes work that is
 * still going: the call stops that request's run and sends the line in its place ([Corrections]). A line that only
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
    private val WORD = Regex("[\\p{L}\\p{N}']+")
    private val LEAD_INS = setOf("okay", "ok", "oh", "um", "uh", "er", "erm", "hmm", "hey", "sorry", "please", "so", "well")
    private val CANCELS = listOf("scratch that", "cancel that", "cancel it", "never mind that", "forget that", "forget it")
    private val PAUSES = listOf("no wait", "wait no")
    private val STRONG = CANCELS + PAUSES + listOf("not that", "i meant", "i mean", "make it", "change it", "change that")
    private val WEAK = listOf("actually", "no", "don't", "dont", "do not", "wait")

    /** Words too common to name a request by. */
    private val SMALL = setOf(
        "the", "a", "an", "to", "of", "and", "or", "it", "that", "this", "for", "in", "on", "at", "me", "my", "is", "be",
        "do", "with", "your", "you", "i", "we", "us", "them", "then", "please", "just", "one", "what", "what's", "can",
        "could", "would", "will", "should", "now", "there", "here", "all", "some", "any", "not", "but", "so", "too",
    )

    private fun tokens(text: String): List<String> = WORD.findAll(text.lowercase().replace('’', '\'')).map { it.value }.toList()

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

    /** A completed pause needs actual instructions. It cannot answer a card or become a new turn. */
    internal fun incompleteChange(text: String, names: List<String>): Boolean {
        val (marker, rest) = marked(said(text, names)) ?: return false
        if (marker !in STRONG || marker in CANCELS) return false
        val request = said(rest.joinToString(" "), names).joinToString(" ")
        return request.isEmpty() || (marker in PAUSES && YesOrNoRules.judge(request) != JudgeAnswer.YesOrNo.Unclear)
    }

    /** Both orders can cut speech and introduce a correction of unfinished work. */
    internal fun playbackMarker(text: String, names: List<String>): String? =
        marked(said(text, names))?.first?.takeIf { it in PAUSES }

    // Playback consumes "wait" but leaves "no". Look past it for an address and a job, keeping
    // the actual words in the request: "wait, no more email" must never become "more email".
    private val leadingNo = Regex("""^no(?:[\s,.;:!?-]+|$)""", RegexOption.IGNORE_CASE)
    internal fun afterMarker(marker: String?, text: String): String =
        if (marker == "wait no") text.replaceFirst(leadingNo, "") else text

    /** A name after the stop belongs to addressing. Matching it could pick any of that bot's jobs. */
    internal fun playbackRequest(marker: String, text: String, names: List<String>): String? {
        val rest = said(afterMarker(marker, text), names).joinToString(" ")
        // A simple answer over a reading ("no wait, yes") cannot authorize it or change work.
        return if (rest.isEmpty() || YesOrNoRules.judge(rest) != JudgeAnswer.YesOrNo.Unclear) null else "$marker, $rest"
    }

    /** The index in [outstanding] (a bot's requests still going, oldest first, as said) of the one [text] corrects. */
    fun target(text: String, outstanding: List<String>, names: List<String>): Int? {
        if (outstanding.isEmpty()) return null
        val (marker, rest) = marked(said(text, names)) ?: return null
        val strong = marker in STRONG
        if (rest.isEmpty() && marker !in CANCELS) return null
        // “Instead” points back, but two replacements can both contain it. It cannot name a job.
        val content = rest.filter { it.length >= 3 && it !in SMALL && it != "instead" }.toSet()
        val named = outstanding.indices.filter { i -> tokens(outstanding[i]).any { it in content } }
        if (named.isNotEmpty()) return named.last()
        val pointsBack = "instead" in rest || rest.windowed(2).any { it == listOf("the", "other") }
        return if (strong || pointsBack) outstanding.lastIndex else null
    }

    /** Whether [text] only cancels ("scratch that"), asking for nothing in its place. */
    fun cancelOnly(text: String, names: List<String>): Boolean {
        val (marker, rest) = marked(said(text, names)) ?: return false
        return marker in CANCELS && rest.all { it in LEAD_INS }
    }
}
