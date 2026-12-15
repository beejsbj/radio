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
 * not sent, Radio asks who it was for, and the gate closes. Saying a bot's name and nothing more ([bareName]) sends the
 * held lines to that bot, in order: each line only within [CLAIM_MS] of its own hold, and at most the newest
 * [MOST_CLAIMED]. Otherwise they are let go ([expired]), never having left the phone, the transcript or a mark.
 */
internal class AsideGuard {
    private class Held(val line: JudgeQueue.Line, val at: Long)

    private val waiting = mutableListOf<Held>()

    /** Lines held back, waiting for a name. */
    val holding: Boolean get() = waiting.isNotEmpty()

    /** Hold [line] at [at]; true when it is the first of a run, so Radio asks once. */
    fun held(line: JudgeQueue.Line, at: Long): Boolean {
        val first = waiting.isEmpty()
        waiting += Held(line, at)
        return first
    }

    /** The held lines still inside their own time at [at], in order, the newest [MOST_CLAIMED] of them (#48 round 1).
     *  All are released either way. */
    fun claimed(at: Long): List<JudgeQueue.Line> {
        val lines = waiting.filter { at - it.at <= CLAIM_MS }.map { it.line }.takeLast(MOST_CLAIMED)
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

        /**
         * The most held lines one name sends (#48 round 1). A request split by pauses rarely runs past three lines;
         * a longer unnamed run is more likely a conversation with the room, and the newest lines are the ones the name
         * follows. The older ones are let go. Chosen, not measured.
         */
        const val MOST_CLAIMED = 3

        /** Words that may come before a bare name or the claim: "oh, Otto", "um, that was for Otto". Never "yes" or
         *  "okay": "Otto, yes" may answer a card, and must never send a held aside. */
        private val OPENERS = setOf("oh", "um", "uh", "hey", "so", "sorry", "well")
        /** Words that may come after it: "Otto, please". */
        private val CLOSERS = setOf("please", "thanks", "sorry")
        /** What may come between the openers and "for <name>": "that was for Otto", "that's for Rose", "for Otto". */
        private val FOR_FORMS = listOf(
            emptyList(), listOf("thats"), listOf("that", "was"), listOf("that", "is"), listOf("this", "is"),
            listOf("it", "was"), listOf("its"), listOf("that", "one", "was"),
        )

        /**
         * The bot [transcript] claims held lines for, if it is one of [bots]: its name alone ("Otto."), or with an
         * explicit "for" ("for Otto", "that's for Rose", "that was for Otto"), give or take an opener or a "please".
         * Never a question ("is it Rose?", "that was for Otto?"), and never a name with other words ("it's Rose",
         * "was that Otto"): a claim is no looser than a line that calls a bot by name (#48 round 1, Opus B1).
         */
        fun bareName(transcript: String, bots: List<CallBot>): CallBot? {
            if ('?' in transcript) return null
            var words = transcript.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
            words = words.dropWhile { it in OPENERS }.dropLastWhile { it in CLOSERS }
            for (bot in bots) {
                val name = bot.name.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
                if (words == name) return bot
                if (FOR_FORMS.any { words == it + "for" + name }) return bot
            }
            return null
        }
    }
}
