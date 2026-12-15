package dev.burooj.cockpitradio.call

/**
 * Keeps an aside on the phone (T-312; spec T-309, stories 21 to 24). Part of the [CallEngine], kept in its own class.
 *
 * A turn the bot receives runs: its tools, approvals and memory act at once, and a stop afterwards can't undo them.
 * Hermes Agent can't run a turn on trial, so with an enrolled voice a line reaches the bot only with authority:
 *  - **a clear address**: it calls a bot by name ("Otto, …"), which the phone hears by itself; or
 *  - **the judge chain's verdict** that it was for a bot.
 *
 * The phone's rules answering for a missing, failed or slow chain give a line with no name none: it is [held] here,
 * not sent, Radio asks who it was for, and the gate closes. Saying a bot's name as a claim ([bareName]) sends the
 * held lines to that bot as one turn, in the order said: each line only within [CLAIM_MS] of its own hold, counted to
 * when the name was said. Otherwise they are let go ([expired]), never having left the phone, the transcript or a mark.
 */
internal class AsideGuard {
    private class Held(val line: JudgeQueue.Line, val at: Long)

    private val waiting = mutableListOf<Held>()
    private var lastStop = Long.MIN_VALUE

    /** Stop retires earlier holds, including lines whose verdict has yet to arrive. A late stop leaves newer lines alone. */
    fun stopped(at: Long) {
        lastStop = maxOf(lastStop, at)
        waiting.removeAll { it.line.endedAt <= lastStop }
    }

    /** Lines held back, waiting for a name. */
    val holding: Boolean get() = waiting.isNotEmpty()

    /** Hold [line] at [at]; true when it is the first of a run, so Radio asks once. */
    fun held(line: JudgeQueue.Line, at: Long): Boolean {
        if (line.endedAt <= lastStop) return false
        val first = waiting.isEmpty()
        waiting += Held(line, at)
        return first
    }

    /** The held lines still inside their own time at [at], when the name was said (#48 round 3, Opus B), in order,
     *  every one of them: the windows bound the run, and a request without its head is worse than none (#48 round 2).
     *  All are released either way. */
    fun claimed(at: Long): List<JudgeQueue.Line> {
        val lines = waiting.filter { at - it.at <= CLAIM_MS }.map { it.line }
        waiting.clear()
        return lines
    }

    /** Let go of each held line whose own time has passed by [at]. */
    fun expired(at: Long) {
        waiting.removeAll { at - it.at > CLAIM_MS }
    }

    fun clear() = waiting.clear()

    companion object {
        /** How long a held line waits for a bot's name, counted from its own hold. Chosen, not measured. */
        const val CLAIM_MS = 10_000L

        /** Words that may come before a bare name or the claim: "oh, Otto", "um, that was for Otto". Never "yes" or
         *  "okay": "Otto, yes" may answer a card, and must never send a held aside. */
        private val OPENERS = setOf("oh", "um", "uh", "hey", "so", "sorry", "well")
        /** Words that may come after it: "Otto, please". */
        private val CLOSERS = setOf("please", "thanks", "sorry")
        /** Fixed words that may follow the name when it comes first: "Otto, that was for you", "Otto, go ahead"
         *  (#48 round 3, Codex P1). Nothing else may: "Otto, go ahead and delete it" is a request of its own. */
        private val TAILS = listOf(
            listOf("that", "was", "for", "you"), listOf("thats", "for", "you"), listOf("that", "is", "for", "you"),
            listOf("go", "ahead"),
        )
        /** What may come between the openers and "for <name>": "that was for Otto", "that's for Rose", "for Otto". */
        private val FOR_FORMS = listOf(
            emptyList(), listOf("thats"), listOf("that", "was"), listOf("that", "is"), listOf("this", "is"),
            listOf("it", "was"), listOf("its"), listOf("that", "one", "was"),
        )

        /**
         * The bot [transcript] claims held lines for, if it is one of [bots]: its name alone ("Otto."), the name first
         * with a fixed tail ("Otto, that was for you", "Otto, go ahead"), or with an explicit "for" ("for Otto",
         * "that's for Rose", "that was for Otto"), give or take an opener or a "please". The words keep their order: a
         * name inside a question ("was Otto talking to you") is no claim (#48 round 3).
         * Never a name with other words ("it's Rose", "is it Rose", "was that Otto"): a claim is no looser than a line
         * that calls a bot by name (#48 round 1, Opus B1). Punctuation plays no part: the phone's recognizer writes
         * none, so a name alone said as a question ("Otto?") claims (#48 round 2).
         */
        fun bareName(transcript: String, bots: List<CallBot>): CallBot? {
            var words = transcript.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
            words = words.dropWhile { it in OPENERS }.dropLastWhile { it in CLOSERS }
            for (bot in bots) {
                val name = bot.name.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
                if (words == name) return bot
                if (TAILS.any { words == name + it }) return bot
                if (FOR_FORMS.any { words == it + "for" + name }) return bot
            }
            return null
        }
    }
}
