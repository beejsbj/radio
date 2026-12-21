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
 * - For a mark: the turn it is about (a live turn too: T-351), whether Burooj was waiting for an answer or
 *   hearing one, and the call's mode when he said it. These are placed by when he said it (the spotter's hit whenever there was one; only a
 *   marker the transcript alone heard is placed at the start of its stretch, where the marker comes: T-261),
 *   against when each turn was sent, began to play and stopped, not by the call's state when the transcript
 *   arrived; turns sent in the same step come after the mark.
 * - A turn the judge takes back ([CallAction.TakeBackTurn], T-298) was never a turn for the bot: it leaves every
 *   list here, so no mark, cue or timing is ever put on it.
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

    /** The latest time of any event seen. An event can arrive stamped earlier than one handled before it (the app
     *  stamps playback before its serial queue), but what the engine does with it happens after both (T-351). */
    private var latestAt = Long.MIN_VALUE

    /** Timings of replies playing now, by utterance id, recorded when they stop. */
    private val playing = linkedMapOf<String, TurnTiming>()

    /** Cues asked for and not yet heard to sound: the player's report matches the oldest by its words. */
    private val unsounded = ArrayDeque<AskedCue>()

    /** When a turn was sent, when its answer began to play, and when it stopped (or stopped waiting). A [live]
     *  turn went to the live voice, whose reply begins and ends with its own speaking, not a player's (T-351). */
    private class Span(val turnId: String, val sentAt: Long, val live: Boolean = false, val botId: String? = null) {
        var firstAudioAt: Long? = null
        var endedAt: Long? = null
    }

    /** The call's recent turns, oldest first: what a mark is placed by. */
    private val spans = ArrayDeque<Span>()

    /** The call's mode from each time it changed, oldest first: a mark takes the mode it was said in (T-351). */
    private val modes = ArrayDeque<Pair<Long, CallMode>>()

    fun saw(event: CallEvent, actions: List<CallAction>): List<CallAction> {
        latestAt = maxOf(latestAt, event.at)
        // A turn taken back in this step is gone before anything of the step is placed.
        actions.forEach { if (it is CallAction.TakeBackTurn) forget(it.clientTurnId) }
        when (event) {
            is CallEvent.CallStarted -> switched(event.at, event.mode)
            is CallEvent.Run -> run(event.at, event.event)
            // Local Direct reports use the utterance id itself. A normal Direct
            // reply has a caller turn id and gets its timing from recorded().
            is CallEvent.Playback -> span(event.utteranceId)?.let {
                if (event.state == PlaybackState.Started) it.firstAudioAt = event.at else it.endedAt = event.at
            }
            is CallEvent.CueSounding -> if (event.sounding) sounded(event)
            // The live voice stopped speaking: the reply it was giving has ended.
            is CallEvent.LiveVoice -> if ((event.event as? LiveVoiceEvent.Speaking)?.started == false) {
                spans.firstOrNull { it.live && it.firstAudioAt != null && it.endedAt == null }?.endedAt = event.at
            }
            else -> Unit
        }
        // Marks first, among the turns sent before this step: "that felt off. What about tomorrow?" in
        // one breath is about what came before the question, not the question.
        // The stretch's start stands in only for a marker the transcript alone heard; a spotter's hit, held for the
        // transcript or not, keeps its time (PR #43 round 4). The mark says which (T-351).
        val saidBy = (event as? CallEvent.SpeechSegment)?.startedAt
        val marks = ArrayDeque(actions.filterIsInstance<CallAction.MarkFeltOff>().map {
            placed(it.mark, saidBy?.takeUnless { _ -> it.mark.spotted })
        })
        // Turns sent in this step are waiting before any cue of the step is asked: "heard you" comes
        // just ahead of the turn it acknowledges.
        for (action in actions) {
            when (action) {
                is CallAction.SendVoiceTurn -> {
                    waiting[action.clientTurnId] = Waiting()
                    spans += Span(action.clientTurnId, event.at, botId = action.bot.id)
                    while (spans.size > MAX_SPANS) spans.removeFirst()
                }
                // A live turn is a turn a mark can be about, though no bot has it (T-351).
                is CallAction.SendToLiveVoice -> {
                    spans += Span(action.clientTurnId, event.at, live = true)
                    while (spans.size > MAX_SPANS) spans.removeFirst()
                }
                // Asked to play as this event is handled: a reply parked behind a late-reported end is asked no
                // earlier than the bot's finish that was handled before it.
                is CallAction.Speak -> speakAt[action.utteranceId] = latestAt
                else -> Unit
            }
        }
        val out = ArrayList<CallAction>(actions.size + 1)
        for (action in actions) {
            when (action) {
                is CallAction.PlayCue -> asked(event.at, action)
                is CallAction.SwitchMode -> {
                    // Out of live mode, the live voice answers nothing more: its unanswered turns stop waiting here
                    // (the engine sends them to the bot as new turns).
                    if (action.mode != CallMode.Live) spans.forEach { if (it.live && it.endedAt == null) it.endedAt = event.at }
                    switched(event.at, action.mode)
                }
                is CallAction.MarkFeltOff -> {
                    out += CallAction.MarkFeltOff(marks.removeFirst())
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
                span(timing.clientTurnId)?.endedAt = event.at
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
                // Only the backend's own completion, which names its turn. The runtime reports a send the phone
                // couldn't make as a completion with no backend turn id: the bot never had the turn (T-351).
                val client = run.turnId?.let { backendTurns[it] } ?: return
                waiting[client]?.let { if (it.botDoneAt == null) it.botDoneAt = at }
            }
            else -> Unit
        }
    }

    /**
     * A cue asked for now is heard by every turn still waiting for its answer. An older cue with the
     * same words that hasn't sounded by now was skipped by the player (held, not rendered, or dropped by
     * a stop), so the next report of those words is this one's, not its. Shortcut: two cues with the
     * same words asked within one cue's length, both queued, give the first's sounding to the second
     * and leave the first unsounded; matching by the player's own id would be exact.
     */
    private fun asked(at: Long, action: CallAction.PlayCue) {
        val cue = AskedCue(action.cue, action.cue.phrase(action.bot?.name), at)
        unsounded.removeAll { it.phrase == cue.phrase }
        unsounded += cue
        while (unsounded.size > MAX_UNSOUNDED) unsounded.removeFirst()
        waiting.values.forEach { it.cues += cue }
    }

    /** A tone has no words. Match it explicitly so it cannot stand in for a skipped spoken cue. */
    private fun sounded(event: CallEvent.CueSounding) {
        val cue = unsounded.firstOrNull {
            if (event.tone) it.cue == Cue.DeliveryUncertain
            else it.cue != Cue.DeliveryUncertain && (event.phrase.isEmpty() || it.phrase == event.phrase)
        } ?: return
        unsounded.remove(cue)
        cue.soundedAt = event.at
    }

    /** The engine recorded [timing]: add what the clock saw. A reply that began to play is held until it stops. */
    private fun recorded(event: CallEvent, timing: TurnTiming): CallAction? {
        val turn = waiting.remove(timing.clientTurnId)
        val utterance = (event as? CallEvent.Playback)?.utteranceId
        // A reply that ended before its first audio still ended, and the phone saw how and when (T-351). Nothing
        // played, so it has no stalls to count.
        val endedUnheard = (event as? CallEvent.Playback)?.takeIf { it.state != PlaybackState.Started && timing.firstAudioAt == null }
        val full = timing.copy(
            botStartedAt = timing.botStartedAt ?: turn?.botStartedAt,
            botDoneAt = timing.botDoneAt ?: turn?.botDoneAt,
            speakAt = timing.speakAt ?: utterance?.let { speakAt[it] },
            cues = timing.cues.ifEmpty { turn?.cues?.map { HeardCue(it.cue, it.askedAt, it.soundedAt) }.orEmpty() },
            playbackEndedAt = timing.playbackEndedAt ?: endedUnheard?.at,
            playbackEnd = timing.playbackEnd ?: endedUnheard?.let {
                if (it.state == PlaybackState.Finished) PlaybackEnd.Finished else PlaybackEnd.Stopped
            },
        )
        val span = span(full.clientTurnId)
        span?.firstAudioAt = full.firstAudioAt
        if (utterance != null && event is CallEvent.Playback && event.state == PlaybackState.Started && full.firstAudioAt != null) {
            speakAt.remove(utterance)
            playing[utterance] = full
            return null
        }
        // A live reply's first audio: it plays on until the live voice stops speaking.
        if (event is CallEvent.LiveVoice && span?.live == true && full.firstAudioAt != null) return CallAction.RecordTiming(full)
        span?.endedAt = event.at
        return CallAction.RecordTiming(full)
    }

    /** Replies still playing as the call ends: recorded now, before the end, cut short by it. */
    private fun endedWhilePlaying(at: Long): List<CallAction> {
        val ended = playing.values.map {
            span(it.clientTurnId)?.endedAt = at
            CallAction.RecordTiming(it.copy(playbackEndedAt = at, playbackEnd = PlaybackEnd.CallEnded))
        }
        playing.clear()
        return ended
    }

    /** An app warning or recovered report has no caller exchange to attach to feedback. */
    fun directReading(id: String, botId: String, at: Long) {
        spans += Span(id, at, botId = botId)
        while (spans.size > MAX_SPANS) spans.removeFirst()
    }

    /** A local reading has no caller exchange or response latency. Track only its audible
     *  interval, so marks and delayed complaints cannot select a neighbouring conversation. */
    fun readingStarted(turnId: String, at: Long) {
        spans += Span(turnId, at, live = true).apply { firstAudioAt = at }
        while (spans.size > MAX_SPANS) spans.removeFirst()
    }

    private fun span(turnId: String): Span? = spans.lastOrNull { it.turnId == turnId }

    private fun switched(at: Long, to: CallMode) {
        mode = to
        modes += at to to
        while (modes.size > MAX_SPANS) modes.removeFirst()
    }

    /** The call's mode at [t]; before the first change this clock saw, the mode it has now. */
    private fun modeAt(t: Long): CallMode = modes.lastOrNull { it.first <= t }?.second ?: mode

    /** [turnId] was taken back: out of every list, as if it had never been sent. */
    private fun forget(turnId: String) {
        waiting.remove(turnId)
        backendTurns.values.removeAll { it == turnId }
        spans.removeAll { it.turnId == turnId }
        playing.entries.removeAll { (utterance, timing) -> (timing.clientTurnId == turnId).also { if (it) speakAt.remove(utterance) } }
    }

    /** Match an interruption against audio the caller could hear when they began speaking. */
    private fun playingAt(at: Long) = spans.lastOrNull { span ->
        span.firstAudioAt.let { it != null && it <= at } && span.endedAt.let { it == null || at < it }
    }

    fun replyAt(at: Long, botId: String): String? =
        playingAt(at)?.takeIf { it.live || it.botId == botId }?.turnId

    /**
     * Which turn [mark] is about, at the moment it was said: the mark's own time, or the start of the
     * stretch it was said in ([saidBy], given only for a marker the transcript alone heard) if that is
     * earlier. Such a marker is stamped when the transcript arrived; the marker opens a clause (T-261), so
     * the stretch's start is the best guess at when it was said (PR #43 round 3). A spotter's hit is its
     * own time (round 4). The reply playing then, else the newest turn waiting then, else the newest turn
     * sent before.
     */
    private fun placed(mark: FeltOffMark, saidBy: Long?): FeltOffMark {
        val t = saidBy?.let { minOf(mark.at, it) } ?: mark.at
        fun open(span: Span) = span.endedAt.let { it == null || t < it }
        val heard = playingAt(t)
        val waited = spans.lastOrNull { s -> s.sentAt <= t && s.firstAudioAt.let { it == null || t < it } && open(s) }
        val turn = heard ?: waited ?: spans.lastOrNull { it.sentAt <= t }
        val during = if (heard != null) MarkMoment.Playing else if (waited != null) MarkMoment.Waiting else MarkMoment.Listening
        val placedMode = modeAt(t)
        // Keep the hit's timing across fallback, but never carry words across that boundary.
        val sameMode = placedMode == modeAt(mark.saidAt) && (turn == null || turn.live == (placedMode == CallMode.Live))
        return mark.copy(turnId = turn?.turnId, during = during, mode = placedMode, verified = mark.verified && sameMode)
    }

    private companion object {
        /** Cues whose sounding is still expected; older ones were skipped by the player. */
        const val MAX_UNSOUNDED = 16

        /** Turns kept for placing marks: far more than a mark's moment can reach back. */
        const val MAX_SPANS = 32
    }
}
