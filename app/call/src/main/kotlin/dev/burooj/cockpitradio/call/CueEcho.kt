package dev.burooj.cockpitradio.call

/**
 * Takes a cue's own words out of what the microphone heard while it sounded (T-219). The phone
 * knows what each cue said, so the recogniser hearing it back is told from Burooj by its words,
 * not by when it was heard: speech that starts as a cue plays is usually his.
 */
internal object CueEcho {
    /** How much of a word may differ and still be it: the recogniser mishears a clip ("hurt" for "heard"). */
    private const val CLOSE = 0.6

    /**
     * [transcript] without [phrase]: all of it when it is the cue's phrase (the same number of words,
     * each the cue's word or a near mishearing of it that starts with the same letter: "hurt you"
     * for "heard you"), or else, word for word, the cue's words at its start or end (once each).
     * Blank if nothing else is left. A one-word cue is only taken out when it is the whole stretch
     * and exactly the word ("don't" for "Done." is his). So his real short sentences stay: "how are
     * you", "are you", "heard you wait" (keeps "wait"), "are you also…" (Opus 3 and Hydrogen H1 on efd7d1f).
     */
    fun strip(transcript: String, phrase: String, allowMishearing: Boolean = true): String {
        val tokens = transcript.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val want = phrase.split(Regex("\\s+")).map(::norm).filter { it.isNotEmpty() }
        if (tokens.isEmpty() || want.isEmpty()) return tokens.joinToString(" ")
        val n = want.size
        fun words(from: Int, to: Int) = tokens.subList(from, to).map(::norm).filter { it.isNotEmpty() }
        val whole = words(0, tokens.size)
        if (n == 1) return if (whole == want) "" else tokens.joinToString(" ")
        // A deliberate Talk press can start with a similar request, such as "check before rebooting".
        if (whole == want || (allowMishearing && whole.size == n && whole.indices.all { near(whole[it], want[it]) })) return ""
        // A clipped delivery warning must not trigger another delivery. Only discard a
        // whole fragment during the cue, never a partial match in "check before noon".
        if (phrase == Cue.DeliveryUncertain.phrase() && whole.size in 1 until n &&
            whole in want.windowed(whole.size)) return ""
        var from = 0
        var to = tokens.size
        if (to - from > n && words(from, from + n) == want) from += n
        if (to - from > n && words(to - n, to) == want) to -= n
        return tokens.subList(from, to).joinToString(" ")
    }

    private fun norm(word: String) = word.lowercase().filter { it.isLetterOrDigit() }

    /** The word, or a mishearing of it: the same first letter, and not much more than half of it different. */
    private fun near(heard: String, word: String): Boolean =
        heard == word || (heard.isNotEmpty() && heard[0] == word[0] && distance(heard, word) <= CLOSE * maxOf(heard.length, word.length))

    private fun distance(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1)
            next[0] = i
            for (j in 1..b.length) {
                next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            row = next
        }
        return row[b.length]
    }
}
