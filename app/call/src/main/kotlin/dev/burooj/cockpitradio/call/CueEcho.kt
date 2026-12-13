package dev.burooj.cockpitradio.call

/**
 * Takes a cue's own words out of what the microphone heard while it sounded (T-219). The phone
 * knows what each cue said, so the recogniser hearing it back is told from Burooj by its words,
 * not by when it was heard: speech that starts as a cue plays is usually his.
 */
internal object CueEcho {
    /** How far off the cue's words a transcript may be and still be them: the recogniser mishears a clip ("hurt you"). */
    private const val CLOSE = 0.4

    /**
     * [transcript] without [phrase] where it is the whole of it, or its start or end (once each);
     * blank if nothing else is left. A one-word cue is only taken out when it is the whole stretch:
     * a word at the edge of his speech is more likely his.
     */
    fun strip(transcript: String, phrase: String): String {
        val tokens = transcript.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val want = phrase.split(Regex("\\s+")).map(::norm).filter { it.isNotEmpty() }
        if (tokens.isEmpty() || want.isEmpty()) return tokens.joinToString(" ")
        val n = want.size
        val target = want.joinToString(" ")
        fun like(from: Int, to: Int) =
            close(tokens.subList(from, to).map(::norm).filter { it.isNotEmpty() }.joinToString(" "), target)
        if (tokens.size in maxOf(1, n - 1)..(n + 1) && like(0, tokens.size)) return ""
        if (n == 1) return tokens.joinToString(" ")
        var from = 0
        var to = tokens.size
        if (to - from > n && like(from, from + n)) from += n
        if (to - from > n && like(to - n, to)) to -= n
        return tokens.subList(from, to).joinToString(" ")
    }

    private fun norm(word: String) = word.lowercase().filter { it.isLetterOrDigit() }

    private fun close(a: String, b: String): Boolean =
        a.isNotEmpty() && distance(a, b) <= CLOSE * maxOf(a.length, b.length)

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
