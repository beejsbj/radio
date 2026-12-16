package dev.burooj.cockpitradio.call

/**
 * What a take-back still needs once the call has ended (T-354, from T-342's N2 and R1).
 *
 * Ending the call is instant: it never waits for a verdict. But two things a take-back depends on can arrive after it:
 *  - a turn's backend id (its `turn.started`), when the judge took the line back before the turn had started; and
 *  - the judge's verdict itself, when the call ended before it came.
 *
 * The engine hands both to this watch as it ends. The watch plays nothing and keeps no words: it only asks the judge once
 * more about each line whose verdict was lost with the call, and stops the run of a turn the judge says was for the room,
 * as soon as it has the turn's id. It is bounded: [LIMIT_MS] after the end it gives up, with [CallAction.GaveUpStopping].
 *
 * Verdicts are applied in the order the lines were said, however they come back, as the call's own drain does: the gate's
 * state changes with each, so a later line's "for the room" must not close it ahead of an earlier line's verdict. And
 * they are judged against the gate as it stood at the first line still waiting ([gateOpen]), never the live gate, which
 * the end has already moved by settling the lines behind it: a verdict the end applied first would close the gate on
 * an earlier line's re-ask and stop a run that, in the call, would have gone through.
 *
 * An answer already settled at End changes only the copy, after all earlier verdicts. Its turn is never acted on again.
 * This can miss a stop on that turn if an earlier verdict would have closed the gate before it.
 *
 * shortcut: one kind of entry, a take-back's. #45's held hand-off needs a second kind (waiting for another turn to
 * complete) and its own limit; make [Entry] a sealed type then.
 *
 * ADR 0002 holds: it is the call engine, by the judge, that stops a run, and the live voice never does.
 */
internal class TakeBackWatch(
    private val at: Long,
    private val limitMs: Long = LIMIT_MS,
    /**
     * The own-voice gate as it stood when the first line still waiting for its verdict was said: null with no gate, which
     * lets every line through. The watch keeps its own copy and applies each verdict to it, in said-order, so what the end
     * itself did to the live gate (the verdicts it applied to lines after that one) cannot reach the replay.
     */
    private var gateOpen: Boolean?,
) {
    private class Entry(
        val clientTurnId: String,
        val bot: CallBot,
        /** The backend's id for the turn, once known. */
        var turnId: String?,
        /** Asked again, and not yet answered; null once the verdict is in. */
        var questionId: String?,
        /** The judge's answer, held until every verdict before it has been applied. */
        var answer: JudgeAnswer.Addressed? = null,
        /** The judge said it was for the room: stop it as soon as its id is known. */
        var takenBack: Boolean,
    ) {
        /** Answers End already acted on, in speech order between this question and the next. */
        val settledAfter = mutableListOf<JudgeAnswer.Addressed>()
    }

    private val entries = mutableListOf<Entry>()
    private val deadline = at + limitMs

    val open: Boolean get() = entries.isNotEmpty()

    /** The bots whose streams must be followed: those with a turn whose id is not yet known. */
    fun botsToFollow(): List<CallBot> = entries.filter { it.turnId == null }.map { it.bot }.distinctBy { it.id }

    /** A turn taken back already, waiting for its id. */
    fun deferred(clientTurnId: String, bot: CallBot, turnId: String?) {
        entries += Entry(clientTurnId, bot, turnId, questionId = null, takenBack = true)
    }

    /** A turn whose verdict is still to come: [questionId] asks the judge again. */
    fun pending(clientTurnId: String, bot: CallBot, turnId: String?, questionId: String) {
        entries += Entry(clientTurnId, bot, turnId, questionId, takenBack = false)
    }

    /** A gate change only. It needs no follow, stop, question or place in the give-up count. */
    fun settled(answer: JudgeAnswer.Addressed) {
        val previous = entries.lastOrNull()
        // An earlier send forgotten without an id may have left no question to wait for.
        if (previous?.questionId == null) advanceGate(answer) else previous.settledAfter += answer
    }

    private fun advanceGate(answer: JudgeAnswer.Addressed): Boolean {
        val open = gateOpen ?: return true
        return OwnVoiceGate.goes(open, answer).also { gateOpen = it }
    }

    fun handle(event: CallEvent): List<CallAction> {
        if (event !is CallEvent.Run && event !is CallEvent.JudgeAnswered && event !is CallEvent.Tick) return emptyList()
        // Past its limit it stops nothing, whichever event notices first: an id or a verdict that arrives at the limit or
        // later is too late, though the tick has not run yet (Opus on #54, N2).
        if (event.at >= deadline) return if (open) giveUp() else emptyList()
        return when (event) {
            is CallEvent.Run -> (event.event as? RunEvent.TurnStarted)?.let { started(it) }.orEmpty()
            is CallEvent.JudgeAnswered -> (event.answer as? JudgeAnswer.Addressed)?.let { answered(event.questionId, it) }.orEmpty()
            else -> emptyList()
        }
    }

    /** The watch's own timer: a tick at its limit. */
    fun ticks(): List<CallAction> = listOf(CallAction.ScheduleTick(deadline))

    private fun started(event: RunEvent.TurnStarted): List<CallAction> {
        val entry = entries.firstOrNull { it.clientTurnId == event.clientTurnId } ?: return emptyList()
        entry.turnId = event.turnId
        return if (entry.takenBack) stop(entry) else emptyList()
    }

    private fun answered(questionId: String, answer: JudgeAnswer.Addressed): List<CallAction> {
        val entry = entries.firstOrNull { it.questionId == questionId } ?: return emptyList()
        entry.answer = answer
        return applyInOrder()
    }

    /** Apply the verdicts that are in, from the first line said; a verdict waits for those before it. */
    private fun applyInOrder(): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        for (entry in entries.toList()) {
            if (entry.questionId == null) continue
            val answer = entry.answer ?: break
            entry.questionId = null
            val goes = advanceGate(answer)
            entry.settledAfter.forEach { advanceGate(it) }
            if (goes) {
                // It was meant for the bot: nothing to take back.
                entries.remove(entry)
                continue
            }
            entry.takenBack = true
            if (entry.turnId != null) actions += stop(entry)
        }
        return actions
    }

    private fun stop(entry: Entry): List<CallAction> {
        entries.remove(entry)
        return listOf(CallAction.StopBotTurn(entry.bot, entry.turnId!!))
    }

    private fun giveUp(): List<CallAction> {
        val count = entries.size
        entries.clear()
        return listOf(CallAction.GaveUpStopping(count))
    }

    companion object {
        /** How long after the end the watch waits for an id or a verdict (T-354; provisional). */
        const val LIMIT_MS = CallEngine.TAKE_BACK_WATCH_LIMIT_MS
    }
}
