package dev.burooj.cockpitradio.call

/**
 * The wait Burooj hears, turn by turn (T-310; T-309 stories 35 to 37). It reads only what goes into
 * the call engine and what comes out of it ([saw]), so the engine's own turn rules stay where they
 * are, and adds to each [CallAction.RecordTiming] and [CallAction.MarkFeltOff] what it saw:
 *
 * - When the backend said the bot started and finished the turn, and when its reply was asked to play.
 * - The cues and progress ("working on it") asked for while the turn waited for its answer, each with
 *   when the cue player said it began to sound. A cue never starts the answer clock: first audio is
 *   the engine's, from the reply's own [PlaybackState.Started], so a quick "heard you" can't make a
 *   slow answer look fast.
 * - How the reply stopped playing, and its stalls. The engine records a turn's timing at the reply's
 *   first audio; the clock holds it until the reply stops, so what happened while it played is in it.
 *   A call that ends while a reply plays records it then, as [PlaybackEnd.CallEnded].
 * - For a mark: the turn it is about, whether Burooj was waiting for an answer or hearing one, and
 *   the call's mode.
 *
 * It never invents a value: what it didn't see stays null, and [TurnTiming.missing] says why.
 */
internal class WaitClock {
    private var mode = CallMode.Direct

    /** A cue the engine asked for, and when the player said it began to sound. */
    private class AskedCue(val cue: Cue, val phrase: String, val askedAt: Long, var soundedAt: Long? = null)

    /** A turn sent whose answer hasn't begun to play: what was heard while it waited. */
    private class Waiting {
        var botStartedAt: Long? = null
        var botDoneAt: Long? = null
        val cues = mutableListOf<AskedCue>()
    }

    /** Turns waiting for their answer, by client turn id, oldest first. */
    private val waiting = linkedMapOf<String, Waiting>()
    private val backendTurns = mutableMapOf<String, String>()

    /** When each reply was asked to play, by utterance id, until it begins or ends. */
    private val speakAt = mutableMapOf<String, Long>()

    /** Timings of replies playing now, by utterance id, recorded when they stop. */
    private val playing = linkedMapOf<String, TurnTiming>()

    /** Cues asked for and not yet heard to sound: the player's report matches the oldest by its words. */
    private val unsounded = ArrayDeque<AskedCue>()

    /** The newest turn sent, for a mark made while nothing waits or plays. */
    private var lastTurn: String? = null

    fun saw(event: CallEvent, actions: List<CallAction>): List<CallAction> {
        when (event) {
            is CallEvent.CallStarted -> mode = event.mode
            is CallEvent.Run -> run(event.at, event.event)
            is CallEvent.CueSounding -> if (event.sounding) sounded(event.at, event.phrase)
            else -> Unit
        }
        // Turns sent in this step are waiting before any cue of the step is asked: "heard you" comes
        // just ahead of the turn it acknowledges.
        for (action in actions) {
            when (action) {
                is CallAction.SendVoiceTurn -> {
                    waiting[action.clientTurnId] = Waiting()
                    lastTurn = action.clientTurnId
                }
                is CallAction.Speak -> speakAt[action.utteranceId] = event.at
                else -> Unit
            }
        }
        val out = ArrayList<CallAction>(actions.size + 1)
        for (action in actions) {
            when (action) {
                is CallAction.PlayCue -> asked(event.at, action)
                is CallAction.SwitchMode -> mode = action.mode
                is CallAction.MarkFeltOff -> {
                    out += CallAction.MarkFeltOff(placed(action.mark))
                    continue
                }
                is CallAction.RecordTiming -> {
                    recorded(event, action.timing)?.let { out += it }
                    continue
                }
                is CallAction.EndCall -> out += endedWhilePlaying(event.at)
                else -> Unit
            }
            out += action
        }
        if (event is CallEvent.Playback && event.state != PlaybackState.Started) {
            speakAt.remove(event.utteranceId)
            playing.remove(event.utteranceId)?.let { timing ->
                out += CallAction.RecordTiming(timing.copy(
                    playbackEndedAt = event.at,
                    playbackEnd = if (event.state == PlaybackState.Finished) PlaybackEnd.Finished else PlaybackEnd.Stopped,
                    stalls = event.stalls,
                ))
            }
        }
        return out
    }

    private fun run(at: Long, run: RunEvent) {
        when (run) {
            is RunEvent.TurnStarted -> {
                val client = run.clientTurnId ?: return
                val turn = waiting[client] ?: return
                backendTurns[run.turnId] = client
                if (turn.botStartedAt == null) turn.botStartedAt = at
            }
            is RunEvent.TurnCompleted -> {
                val client = run.clientTurnId?.takeIf { it in waiting } ?: run.turnId?.let { backendTurns[it] } ?: return
                waiting[client]?.let { if (it.botDoneAt == null) it.botDoneAt = at }
            }
            else -> Unit
        }
    }

    /** A cue asked for now is heard by every turn still waiting for its answer. */
    private fun asked(at: Long, action: CallAction.PlayCue) {
        val cue = AskedCue(action.cue, action.cue.phrase(action.bot?.name), at)
        unsounded += cue
        while (unsounded.size > MAX_UNSOUNDED) unsounded.removeFirst()
        waiting.values.forEach { it.cues += cue }
    }

    /** The player says a cue began to sound: the oldest asked with those words (any, if it didn't say which). */
    private fun sounded(at: Long, phrase: String) {
        val cue = unsounded.firstOrNull { phrase.isEmpty() || it.phrase == phrase } ?: return
        unsounded.remove(cue)
        cue.soundedAt = at
    }

    /** The engine recorded [timing]: add what the clock saw. A reply that began to play is held until it stops. */
    private fun recorded(event: CallEvent, timing: TurnTiming): CallAction? {
        val turn = waiting.remove(timing.clientTurnId)
        val utterance = (event as? CallEvent.Playback)?.utteranceId
        val full = timing.copy(
            botStartedAt = timing.botStartedAt ?: turn?.botStartedAt,
            botDoneAt = timing.botDoneAt ?: turn?.botDoneAt,
            speakAt = timing.speakAt ?: utterance?.let { speakAt[it] },
            cues = timing.cues.ifEmpty { turn?.cues?.map { HeardCue(it.cue, it.askedAt, it.soundedAt) }.orEmpty() },
        )
        if (utterance != null && event is CallEvent.Playback && event.state == PlaybackState.Started && full.firstAudioAt != null) {
            speakAt.remove(utterance)
            playing[utterance] = full
            return null
        }
        return CallAction.RecordTiming(full)
    }

    /** Replies still playing as the call ends: recorded now, before the end, cut short by it. */
    private fun endedWhilePlaying(at: Long): List<CallAction> {
        val ended = playing.values.map { CallAction.RecordTiming(it.copy(playbackEndedAt = at, playbackEnd = PlaybackEnd.CallEnded)) }
        playing.clear()
        return ended
    }

    /** Which turn [mark] is about: the reply playing, else the newest turn waiting, else the newest sent. */
    private fun placed(mark: FeltOffMark): FeltOffMark {
        val heard = playing.values.lastOrNull()?.clientTurnId
        val waited = waiting.keys.lastOrNull()
        return when {
            heard != null -> mark.copy(turnId = heard, during = MarkMoment.Playing, mode = mode)
            waited != null -> mark.copy(turnId = waited, during = MarkMoment.Waiting, mode = mode)
            else -> mark.copy(turnId = lastTurn, during = MarkMoment.Listening, mode = mode)
        }
    }

    private companion object {
        /** Cues whose sounding is still expected; older ones were skipped by the player. */
        const val MAX_UNSOUNDED = 16
    }
}
