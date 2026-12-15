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
 * not sent, Radio asks who it was for, and the gate closes. Saying a bot's name and nothing more ([claims]) within
 * [CLAIM_MS] sends the held lines to that bot, in order. Otherwise they are let go ([expired]), never having left the
 * phone, the transcript or a mark.
 */
internal class AsideGuard {
    private val waiting = mutableListOf<JudgeQueue.Line>()
    private var heldAt = 0L

    /** Lines held back, waiting for a name. */
    val holding: Boolean get() = waiting.isNotEmpty()

    /** Hold [line] at [at]; true when it is the first, so Radio asks once. */
    fun held(line: JudgeQueue.Line, at: Long): Boolean {
        val first = waiting.isEmpty()
        waiting += line
        heldAt = at
        return first
    }

    /** The lines held, in order, if [at] is still inside their time; they are released either way. */
    fun claimed(at: Long): List<JudgeQueue.Line> {
        val lines = if (at - heldAt <= CLAIM_MS) waiting.toList() else emptyList()
        waiting.clear()
        return lines
    }

    /** Let go of held lines whose time has passed by [at]. */
    fun expired(at: Long) {
        if (waiting.isNotEmpty() && at - heldAt > CLAIM_MS) waiting.clear()
    }

    fun clear() = waiting.clear()

    companion object {
        /** How long a held line waits for a bot's name. Chosen, not measured. */
        const val CLAIM_MS = 10_000L

        /** Words that may come with a bare name: "that was for Otto", "Otto, please", "sorry, I meant Otto". Never a
         *  "yes" or an "okay": "Otto, yes" may answer a card, and must never send a held aside. */
        private val FILLER = setOf(
            "oh", "um", "uh", "hey", "that", "was", "is", "it", "its", "for", "to",
            "you", "please", "sorry", "i", "meant", "talking", "the", "last", "one", "bit",
        )

        /** The bot [transcript] names and says nothing else to, if it is one of [bots]: "Otto." or "That was for Otto". */
        fun bareName(transcript: String, bots: List<CallBot>): CallBot? {
            val words = transcript.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
            for (bot in bots) {
                val name = bot.name.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val at = (0..words.size - name.size).firstOrNull { i -> name.indices.all { words.getOrNull(i + it) == name[it] } } ?: continue
                val rest = words.filterIndexed { i, _ -> i !in at until at + name.size }
                if (rest.all { it in FILLER }) return bot
            }
            return null
        }
    }
}
