package dev.burooj.cockpitradio.call

/**
 * The phone's own answer to the judge's interruption question (T-217): was what Burooj said over a reply "stop"?
 * Used when the plugin's judge chain can't answer (it is off by default, and today it answers only who a line was
 * for) and when the judge takes too long.
 *
 * Provisional (noted on T-217): only a stretch that begins with a stop phrase cuts the reply. Anything else restores
 * it, as speech over a reply was ignored before T-217: a sentence of his that starts some other way is lost, as
 * before, rather than a radio or a TV in the room cutting every reply. The judge chain is where that gets better.
 *
 * The stop phrases, the one list the docs and T-217 give: stop, wait, hold on, hang on, hold up, pause, never mind.
 * Words said to someone in the room ("quiet", "enough", "shush", "cancel that") are not on it (PR #42 round 2).
 */
object InterruptionRules {
    /** What may come between words: spaces and punctuation. */
    private const val SEP = """[\s,.;:!?-]"""

    /** The end of a word, not the start of a longer one ("stopwatch", "that's"). */
    private const val END = """(?![\p{L}\p{N}'’])"""

    private const val STOP_PHRASE = """(?:stop|wait|hold[\s-]+on|hang[\s-]+on|hold[\s-]+up|pause|never[\s-]*mind)$END"""

    /** Said before the stop: "okay, stop", "um, wait", "please stop", "Otto, stop". Bot names come from the call. */
    private val LEAD_INS = listOf("okay", "ok", "no", "oh", "um", "uh", "er", "hey", "please", "sorry", "actually", "radio")

    /** Said after it, and part of it: "hold on a second", "stop talking", "stop it", "wait wait wait". */
    private const val TAIL = """(?:(?:(?:just\s+)?(?:a|one)|for\s+a)\s+(?:sec|second|moment|minute)|talking|please|it|that|there|now)$END"""

    /** Words that ask for nothing: what is left after the stop, if only these, is not a turn. */
    private val FILLER = setOf("um", "uh", "er", "erm", "hmm", "mm", "so", "well", "okay", "ok", "oh", "like", "yeah", "and")

    /** A stretch of at least this many words is the reply's echo when most of its words are the reply's, in order;
     *  a shorter one only when it is a run of the reply's words exactly. */
    private const val MIN_LOOSE_ECHO_WORDS = 3

    private fun stop(names: List<String>): Regex {
        val leads = (LEAD_INS + names.map { it.lowercase() }).distinct().joinToString("|") { Regex.escape(it) }
        return Regex(
            """^$SEP*(?:(?:$leads)$END$SEP+){0,5}$STOP_PHRASE(?:$SEP+(?:$STOP_PHRASE|$TAIL))*$SEP*""",
            RegexOption.IGNORE_CASE,
        )
    }

    /** "Stop" if [transcript] begins with a stop phrase (after any of the lead-ins, or a bot's name in [names]). */
    fun interruption(transcript: String, names: List<String> = emptyList()): JudgeAnswer.Interruption =
        if (stop(names).containsMatchIn(transcript)) JudgeAnswer.Interruption.Stop else JudgeAnswer.Interruption.PlaysOn

    /**
     * What Burooj asked for in [transcript], to send as his turn once it has cut a reply: without the stop phrase it
     * begins with and its tails ("hold on a second", "stop it", "wait wait"), and empty when what is left is only
     * filler. A stretch with no stop phrase is all his words.
     */
    fun withoutStop(transcript: String, names: List<String> = emptyList()): String {
        val rest = transcript.replaceFirst(stop(names), "").trim()
        return if (words(rest).all { it in FILLER }) "" else rest
    }

    /**
     * Whether [heard] is [reply]'s own voice heard back past the echo canceller, never a sentence of his
     * (PR #42 round 2). The rule:
     * - a bare stop (a stop phrase and nothing to send) is never echo, though the reply said the same words:
     *   Burooj's own "wait" must cut a reply that says "wait" somewhere;
     * - a stretch of fewer than three words is echo only as a run of the reply's words, exactly;
     * - a longer one is echo when more than two thirds of its words are the reply's, in order, so a word or two
     *   misheard ("no wait tuesday is try" for "No, wait, Tuesday is dry") still counts.
     */
    fun echoOf(heard: String, reply: String, names: List<String> = emptyList()): Boolean {
        val h = words(heard)
        val r = words(reply)
        if (h.isEmpty() || r.isEmpty()) return false
        if (interruption(heard, names) == JudgeAnswer.Interruption.Stop && withoutStop(heard, names).isEmpty()) return false
        if (h.size < MIN_LOOSE_ECHO_WORDS) {
            if (h.size > r.size) return false
            return (0..r.size - h.size).any { from -> h.indices.all { r[from + it] == h[it] } }
        }
        return inOrder(h, r) * 3 > h.size * 2
    }

    /** How many of [a]'s words are [b]'s, in order: the longest common subsequence. */
    private fun inOrder(a: List<String>, b: List<String>): Int {
        var prev = IntArray(b.size + 1)
        for (x in a) {
            val row = IntArray(b.size + 1)
            for (j in b.indices) row[j + 1] = if (x == b[j]) prev[j] + 1 else maxOf(prev[j + 1], row[j])
            prev = row
        }
        return prev[b.size]
    }

    private fun words(text: String): List<String> =
        text.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
}
