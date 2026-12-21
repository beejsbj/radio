package dev.burooj.cockpitradio.call

/**
 * Burooj's lines that wait on the judge, in the order he said them (T-215, T-216, T-298). Part of the [CallEngine],
 * kept in its own class so the engine only asks it questions at a few points.
 *
 * A line is here for one of two reasons:
 *  - **Held**: not sent yet. It names another bot, it was said while the gate was closed or while the bot was still
 *    working on one of the call's turns, it is a "bye", or a line before it is still held. Only the first held line
 *    is asked about; the ones behind it wait, as they did before T-298.
 *  - **Watched**: sent at once (T-298), with the judge asked at the same time. Its reply waits for the verdict.
 *
 * Verdicts are applied from the front only, however they come back (PR #34 round 2, Opus B1): a later line's answer
 * waits for every earlier line's, so the gate sees the lines in the order they were said. Watched lines are always ahead
 * of held ones: a line is sent at once only when nothing is held.
 */
internal class JudgeQueue {
    /** Track only the matching playback while a correction waits for a name. Never retain the reply text. */
    class FinishedTarget(val run: Corrections.End, val utteranceId: String?) {
        var started = false
        var announced = false
    }

    class Line(
        val text: String,
        val endedAt: Long,
        val speechEndedAt: Long?,
        val quiet: Boolean = false,
        /** A "bye": with the own-voice gate it waits for the gate like any turn, then ends the call (T-220). */
        val farewell: Boolean = false,
        /** The spoken address for the judge, with any bot name stripped along with a stop phrase restored. */
        val addressingText: String = text,
        /** The request this line would change, fixed when spoken, before a later reply can move it. */
        val correction: String? = null,
        /** A possible reference is only for a stale warning. It is never a stop target. */
        val mentioned: String? = null,
        /** Keep the owner through admission. An owner with no target means ask, even if only one job remains. */
        val correctionBotId: String? = null,
        /** Includes "no wait" when playback consumed it. Only for matching a job. */
        val correctionText: String = text,
        /** When Talk opened or the first words began. Recognition and the verdict may arrive much later. */
        val spokenFrom: Long? = null,
        /** Live history only. A completed Talk press cannot authorize a different recipient after a wait. */
        val talkRecipient: CallBot? = null,
    ) {
        /** A proven result outlives the reply only while a name can still claim its correction. */
        var finishedTarget: FinishedTarget? = null

        /** The last spoken word, before recognition and the end-of-turn wait. */
        val spokenAt: Long get() = speechEndedAt ?: endedAt

        /** Set while the judge is deciding about it, since [askedAt]. */
        var questionId: String? = null
        var askedAt: Long = 0
        var answer: JudgeAnswer.Addressed? = null

        /** An earlier admitted change took this line's target. Remember only while the line waits. */
        var correctionSuperseded = false

        /** Set once it was sent while still judged: a watched line (T-298). */
        var sent: Sent? = null
    }

    class Sent(val clientTurnId: String, val bot: CallBot, val line: TranscriptLine, val neededName: Boolean)

    private val lines = ArrayDeque<Line>()

    val all: List<Line> get() = lines

    val front: Line? get() = lines.firstOrNull()

    /** Whether any line is held, not sent yet. */
    val holding: Boolean get() = lines.any { it.sent == null }

    /** The first line not sent yet. */
    val firstHeld: Line? get() = lines.firstOrNull { it.sent == null }

    fun add(line: Line) = lines.addLast(line)

    fun putBack(line: Line) = lines.addFirst(line)

    fun removeFront(): Line = lines.removeFirst()

    /** An accepted Stop retires earlier unsent requests, never a run already under way. */
    fun retireThrough(at: Long): Boolean = lines.removeAll { it.sent == null && !it.farewell && it.spokenAt <= at }

    /** Whether [clientTurnId]'s turn is still watched: its reply must wait. */
    fun watching(clientTurnId: String): Boolean = lines.any { it.sent?.clientTurnId == clientTurnId }

    /** The judge answered [questionId]; false when no line here asked it. */
    fun answered(questionId: String, answer: JudgeAnswer.Addressed): Boolean {
        val line = lines.firstOrNull { it.questionId == questionId } ?: return false
        line.answer = answer
        return true
    }

    fun clear() = lines.clear()
}
