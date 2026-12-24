package dev.burooj.cockpitradio.voice

/**
 * Checks whether words recognised while Radio speaks are Radio's own reply leaking back into the
 * microphone rather than someone interrupting.
 *
 * Ported from Kyllene's `voice/BargeIn.kt` (`isTtsEcho` / `sequenceRatio`).
 */
object EchoMatcher {
    private const val ECHO_SIMILARITY = 0.6

    /** Below this length a short cut-in like "yes" or "stop" could match a substring of the reply. */
    private const val MIN_ECHO_FRAGMENT = 10

    private val WHITESPACE = Regex("""\s+""")

    fun isTtsEcho(
        transcript: String,
        spoken: String,
    ): Boolean {
        val a = echoForm(transcript)
        val b = echoForm(spoken)
        if (a.isEmpty() || b.isEmpty()) return false
        if (sequenceRatio(a, b) >= ECHO_SIMILARITY) return true
        if (a.size < MIN_ECHO_FRAGMENT || a.size >= b.size) return false

        val need = HashMap<Int, Int>()
        a.forEach { need[it] = (need[it] ?: 0) + 1 }
        val have = HashMap<Int, Int>()
        var shared = 0

        fun add(x: Int) {
            val n = have[x] ?: 0
            have[x] = n + 1
            if (n < (need[x] ?: 0)) shared++
        }

        fun drop(x: Int) {
            val n = have.getValue(x)
            have[x] = n - 1
            if (n <= (need[x] ?: 0)) shared--
        }

        for (j in a.indices) add(b[j])
        for (start in 0..b.size - a.size) {
            if (start > 0) {
                drop(b[start - 1])
                add(b[start + a.size - 1])
            }
            if (shared >= a.size * ECHO_SIMILARITY && sequenceRatio(a, b.subList(start, start + a.size)) >= ECHO_SIMILARITY) {
                return true
            }
        }
        return false
    }

    private fun echoForm(text: String): List<Int> {
        val s = text.replace(WHITESPACE, " ").trim().lowercase()
        val points = ArrayList<Int>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                points += ((c.code - 0xD800) shl 10) + (s[i + 1].code - 0xDC00) + 0x10000
                i += 2
            } else {
                points += c.code
                i++
            }
        }
        return points
    }

    internal fun <T> sequenceRatio(
        a: List<T>,
        b: List<T>,
    ): Double {
        val total = a.size + b.size
        if (total == 0) return 1.0
        val b2j = HashMap<T, MutableList<Int>>()
        b.forEachIndexed { j, x -> b2j.getOrPut(x) { mutableListOf() } += j }
        if (b.size >= 200) {
            val ntest = b.size / 100 + 1
            b2j.entries.removeAll { it.value.size > ntest }
        }

        fun longest(
            alo: Int,
            ahi: Int,
            blo: Int,
            bhi: Int,
        ): Triple<Int, Int, Int> {
            var besti = alo
            var bestj = blo
            var best = 0
            var j2len = HashMap<Int, Int>()
            for (i in alo until ahi) {
                val next = HashMap<Int, Int>()
                for (j in b2j[a[i]].orEmpty()) {
                    if (j < blo) continue
                    if (j >= bhi) break
                    val k = (j2len[j - 1] ?: 0) + 1
                    next[j] = k
                    if (k > best) {
                        besti = i - k + 1
                        bestj = j - k + 1
                        best = k
                    }
                }
                j2len = next
            }
            while (besti > alo && bestj > blo && a[besti - 1] == b[bestj - 1]) {
                besti--
                bestj--
                best++
            }
            while (besti + best < ahi && bestj + best < bhi && a[besti + best] == b[bestj + best]) {
                best++
            }
            return Triple(besti, bestj, best)
        }

        var matches = 0
        val queue = ArrayDeque(listOf(intArrayOf(0, a.size, 0, b.size)))
        while (queue.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = queue.removeLast()
            val (i, j, k) = longest(alo, ahi, blo, bhi)
            if (k > 0) {
                matches += k
                if (alo < i && blo < j) queue.addLast(intArrayOf(alo, i, blo, j))
                if (i + k < ahi && j + k < bhi) queue.addLast(intArrayOf(i + k, ahi, j + k, bhi))
            }
        }
        return 2.0 * matches / total
    }
}
