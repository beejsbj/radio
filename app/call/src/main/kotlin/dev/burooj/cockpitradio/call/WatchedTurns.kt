package dev.burooj.cockpitradio.call

/**
 * Turns sent at once while the judge still decides about them (T-298; spec story 15). Part of the
 * [CallEngine], kept in its own class so the engine only asks it questions at a few points.
 *
 * With the own-voice gate open, Burooj's turn that names no other bot doesn't wait for the judge: it is
 * sent the moment it ends, and the judge is asked about it at the same time. The judge only watches. Each
 * watch is decided in the order the turns were said, as the turns themselves were when they waited: by the
 * judge's answer, or by the phone's rules once [CallEngine.JUDGE_TIMEOUT_MS] has passed without one. A later
 * answer that comes first waits for the earlier ones, so the gate sees the turns in order.
 *
 * Until a watch is decided its turn's reply is not spoken (the engine keeps it, [CallEngine]): a line that
 * proves to be for the room must never be answered aloud. The judge is usually quicker than the bot.
 */
internal class WatchedTurns {
    class Watch(
        val questionId: String,
        val clientTurnId: String,
        val bot: CallBot,
        val line: TranscriptLine,
        val askedAt: Long,
    ) {
        var answer: JudgeAnswer.Addressed? = null
    }

    private val watches = ArrayDeque<Watch>()

    fun watch(watch: Watch) {
        watches.addLast(watch)
    }

    /** Whether [clientTurnId]'s turn is still watched: its reply must wait. */
    fun watching(clientTurnId: String): Boolean = watches.any { it.clientTurnId == clientTurnId }

    /** The judge answered [questionId]; false when it isn't a watch's question. */
    fun answered(questionId: String, answer: JudgeAnswer.Addressed): Boolean {
        val watch = watches.firstOrNull { it.questionId == questionId } ?: return false
        watch.answer = answer
        return true
    }

    /**
     * The watches decided by [at], oldest first, each with its answer: the judge's, or [rules]' for one asked
     * [timeoutMs] or more ago. Stops at the first one still undecided.
     */
    fun decided(at: Long, timeoutMs: Long, rules: (Watch) -> JudgeAnswer.Addressed): List<Pair<Watch, JudgeAnswer.Addressed>> {
        val out = mutableListOf<Pair<Watch, JudgeAnswer.Addressed>>()
        while (watches.isNotEmpty()) {
            val head = watches.first()
            val answer = head.answer ?: if (at - head.askedAt >= timeoutMs) rules(head) else break
            watches.removeFirst()
            out += head to answer
        }
        return out
    }

    fun clear() = watches.clear()
}
