package dev.burooj.cockpitradio.call

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Saved words only. The original stream must still be continuous when
 * the worker takes the request, even if the engine already queued it. */
class CorrectionPermit(
    private val whenCurrent: suspend (() -> Boolean) -> Boolean = { claim -> claim() },
    private val connected: () -> Boolean = { true },
) {
    private val pending = AtomicBoolean(true)
    internal val valid get() = pending.get() && connected()
    internal fun revoke() = pending.set(false)
    internal fun admit(): Boolean = pending.getAndSet(false) && connected()
    suspend fun awaitAdmission(): Boolean = whenCurrent(::admit).also { if (!it) revoke() }
}

/** Shared by the engine and the socket for one unanswered turn. A read can race
 *  fallback. More reads may follow the first, but the turn cannot take both routes. */
class LiveTurnRoute internal constructor() {
    /** A question to read on the phone instead of sending this turn to the provider. */
    var question: String? = null
        internal set

    /** A local notice cannot arm an answer to a question. */
    var notice: String? = null
        internal set
    val reading: String? get() = question ?: notice

    /** Set when the socket admits this local reading, never by a provider frame.
     *  Only changes the wait for first audio. It cannot establish playback or consent. */
    @Volatile var rendering = false
        private set
    fun beginRendering() { rendering = true }

    private val owner = AtomicReference<CallMode?>()
    fun beginRead() = owner.compareAndSet(null, CallMode.Live) || owner.get() == CallMode.Live
    /** A focus interruption is a local stop, even if a disconnect reaches the engine before quiet. */
    fun interruptPlayback() { owner.compareAndSet(null, CallMode.Live) }
    internal fun beginTransfer() = owner.compareAndSet(null, CallMode.Direct)
}

/** A queued withdrawal skips the whole reading. Once claimed, keep its callback
 *  slot but let the player see revocation through admission of each audio write. */
class PendingLiveResult internal constructor(val reading: String, val verifiedResult: Boolean) {
    private enum class State { Queued, Rendering, Withdrawn }
    private val state = AtomicReference(State.Queued)
    internal fun withdraw() = state.getAndSet(State.Withdrawn) == State.Queued
    fun beginReading() = state.compareAndSet(State.Queued, State.Rendering).also { if (it) awaitingAudio = false }

    /** Lost audio focus cut the reading. False if it was withdrawn and must not be read again. */
    fun defer() = state.compareAndSet(State.Rendering, State.Queued).also { if (it) awaitingAudio = true }

    /** Another app or a phone call has the audio. That time is not the reading's delay. */
    @Volatile var awaitingAudio = false
    internal val claimed get() = state.get() != State.Queued
    val withdrawn get() = state.get() == State.Withdrawn

    // Feedback can target the reading before the device accepts the first frame.
    // Race only that write against the deadline, never the rest of playback.
    private val writingFirstFrame = AtomicBoolean()
    fun beginFirstWrite() { writingFirstFrame.set(true) }
    fun endFirstWrite() { writingFirstFrame.set(false) }
    internal fun expireFirstWrite(): Boolean {
        if (!writingFirstFrame.compareAndSet(true, false)) return false
        withdraw()
        return true
    }
}

/**
 * Everything the call engine asks the rest of the app to do (spec: Call engine). The engine only
 * decides; adapters act: the audio front, the speaker, the backend client, the live-voice client,
 * the judge client and the transcript.
 *
 * Rules emit the push-to-talk subset (T-211) and hands-free turns (T-213) today; the rest are named
 * so later tickets add rules, not types.
 */
sealed interface CallAction {
    /** Let Burooj's speech through to the call, or stop letting it through. With push-to-talk the
     *  gate is open exactly while the talk control is on; nothing is transcribed while it is shut. */
    data object OpenGate : CallAction
    data object CloseGate : CallAction

    /** Talk to another bot from now on (T-215). */
    data class SwitchBot(val bot: CallBot) : CallAction

    /** Change between live and direct mode, between turns (T-225). */
    data class SwitchMode(val mode: CallMode) : CallAction

    /**
     * Direct mode: send Burooj's turn to [bot] as a voice turn. It reaches Hermes Agent as a voice
     * message holding only the transcript. [clientTurnId] comes back on the bot's run events.
     */
    data class SendVoiceTurn(
        val bot: CallBot, val text: String, val clientTurnId: String, val correction: CorrectionPermit? = null,
        /** A Live request already displayed before the switch. Keep its original feedback permissions. */
        val transferredLine: TranscriptLine? = null,
    ) : CallAction

    /**
     * A turn sent at once while the judge was still deciding about it, which the judge then heard as meant
     * for someone in the room (T-298): stop its run, and take its [line] out of the call's transcript. Its
     * reply is never spoken.
     */
    data class TakeBackTurn(val bot: CallBot, val clientTurnId: String, val line: TranscriptLine) : CallAction

    /** Stop the backend's run of [turnId], one of [bot]'s turns the call took back (T-298, with T-301's route). Only that
     *  turn: the bot's other work goes on. Asked for once its id is known, so at the take-back or at its TurnStarted. */
    data class StopBotTurn(val bot: CallBot, val turnId: String) : CallAction

    /** Live mode: the app passes a job to [bot], because the judge heard an ask or a change
     *  (ADR 0002; T-226). Its run reports back under [clientTurnId], as a voice turn's does. */
    data class StartHandOff(val bot: CallBot, val text: String, val clientTurnId: String) : CallAction

    /** Live mode: give the live voice Burooj's turn (T-225), with [note], the call's silent word on it: whether the app
     *  passed it to a bot (T-226). The note goes in just before the turn, for the voice alone. [clientTurnId] is the
     *  live turn's own id, as its timing names it (T-351). */
    data class SendToLiveVoice(
        val text: String, val clientTurnId: String, val note: String? = null, val route: LiveTurnRoute = LiveTurnRoute(),
    ) : CallAction

    /**
     * Live mode (T-225): an exchange with the live voice, [lines] (Burooj's turn, then what the live voice said),
     * is kept in Radio's own conversation, never a bot's: the live voice is Radio, the app. [exchangeId] makes a
     * retry the same append. Only an admitted conversation can opt in to one transient retry.
     */
    data class KeepLiveExchange(
        val exchangeId: String, val lines: List<TranscriptLine>, val retryEligible: Boolean = false,
    ) : CallAction
    data class PassContextToLiveVoice(
        val text: String, val spoken: Boolean, val relayTurnId: String? = null, val pendingResult: PendingLiveResult? = null,
    ) : CallAction

    /**
     * Say [text] aloud in [voice]. Playback reports back with [utteranceId]. [cutIfDucked]: a card's reading, which
     * must be heard whole: if another app asks to play over it (a navigation prompt), it is stopped and reported
     * stopped, not played on quietly underneath (T-345). Every other line ducks as before.
     */
    data class Speak(
        val utteranceId: String, val text: String, val voice: String, val cutIfDucked: Boolean = false,
        /** Only a verified Live hand-off carried over to Direct gets the same two notes. */
        val verifiedResult: Boolean = false,
    ) : CallAction {
        // Speech can start while the track is being made, or Started can still
        // be on its way to the engine. Only one side can take the first frame.
        // The reservation is independent of the chime. Direct correction notices
        // can lose their quotation before the track starts, too.
        /** The engine sets this only for a card inviting more than a denial, before dispatch. */
        var requiresUnlockedPhone = false
            internal set
        private val pending = AtomicBoolean(true)
        fun beginPlayback() = pending.getAndSet(false)
        internal fun deferReport() = pending.getAndSet(false)
    }

    /**
     * The bot did not answer [clientTurnId]: its turn failed or was cancelled, ended with nothing
     * to say, could not be sent, was lost to a backend restart, or went unanswered too long. The
     * call carries on. An unanswered send may still have reached the bot ([Cue.DeliveryUncertain]).
     */
    data class NoAnswer(val bot: CallBot, val clientTurnId: String) : CallAction

    /** The Direct request may have run. Mark its own line even with cues off. */
    data class CheckBeforeRepeating(val clientTurnId: String) : CallAction

    /** Only the row changes. A reply after the deadline is never spoken or used for feedback. */
    data class LateDirectReply(val clientTurnId: String) : CallAction

    /**
     * Play a prepared cue (T-219). [bot] is set only for [Cue.Switching].
     * [warningFor] identifies a Direct request whose notice must still apply at playback.
     * Both kinds wait for quiet. A connectivity cue has no request. No request text travels here.
     */
    data class PlayCue(val cue: Cue, val bot: CallBot? = null, val warningFor: String? = null) : CallAction
    /** Yield the floor even if an earlier cue has yet to start on the audio worker. */
    data object StopCues : CallAction

    /** Lower, restore or cut what is playing (T-217). Push-to-talk stops it. */
    data object DuckPlayback : CallAction
    data object ResumePlayback : CallAction
    /** A Live complaint is about one audible reply. Its stop can reach the player after that reply ended. */
    data class StopPlayback(val liveTurnId: String? = null) : CallAction

    /**
     * Answer a bot's approval ([approved]: once, else deny; never session or always) or its question with [text]
     * (T-218, [SpokenApprovals]). Never emitted by a call that started on a locked phone
     * ([CallEvent.CallStarted.startedLocked], T-293 gap 7), and the runtime refuses it for one too.
     */
    data class AnswerApproval(val botId: String, val requestId: String, val approved: Boolean) : CallAction
    data class AnswerQuestion(val botId: String, val requestId: String, val text: String) : CallAction

    /** Put the judge a closed question; its answer comes back as [CallEvent.JudgeAnswered]
     *  (T-215). */
    data class AskJudge(val questionId: String, val question: JudgeQuestion) : CallAction

    /** Add a line to the call's transcript. Transcripts and timings are all a call keeps; never
     *  audio. */
    data class AppendTranscript(val line: TranscriptLine) : CallAction

    /** Burooj said "Radio, that felt off" (T-214): save [mark] to the feedback intake. The phrase
     *  itself is never sent to the bot. */
    data class MarkFeltOff(val mark: FeltOffMark) : CallAction

    /** A separate per-mark request. Only the runtime has the existing screen transcript. */
    data class IncludeFeedbackWords(val allowed: Boolean, val liveTurnId: String?, val requestedAt: Long) : CallAction

    /** A turn's timings are complete (T-214): its reply began to play, or never will. */
    data class RecordTiming(val timing: TurnTiming) : CallAction

    data class EndCall(val reason: EndReason, val unsentHandOffs: Int = 0) : CallAction

    /** Feed the engine a [CallEvent.Tick] at [at] (call time), so a timed rule can fire then
     *  (T-213: the end of a pause). An earlier event may make it moot; the engine ignores those. */
    data class ScheduleTick(val at: Long) : CallAction
}

data class TranscriptLine(
    val at: Long,
    val speaker: Speaker,
    val text: String,
    /** Joins only admitted conversation lines to their turn. Cards, cues and asides have no id. */
    val turnId: String? = null,
    /** The Live player can have the words before it finishes playing the audio. */
    val readyAt: Long? = null,
    /** Display only. Never makes words eligible for feedback ([turnId]). */
    val directRequestId: String? = null,
    /** Only a Direct reply still queued at End. Absence does not prove that playback finished. */
    val unplayedAtEnd: Boolean = false,
)

sealed interface Speaker {
    data object Burooj : Speaker
    data class Bot(val botId: String) : Speaker
    data object Radio : Speaker
}

/**
 * What Burooj can hear without looking (T-219): "heard you", "working", "done", "switching to
 * <bot>", "needs a yes or no", "switching to direct mode", "no signal", the two admission prompts
 * (T-312) and a warning when delivery is uncertain (T-309).
 */
enum class Cue { HeardYou, Working, Done, Switching, NeedsYesOrNo, SwitchedToDirect, NoSignal, WhoFor, RepeatRequest, DeliveryUncertain }

/** The words Hermes says for this cue (T-219); [botName] is who "switching to" names. */
fun Cue.phrase(botName: String? = null): String = when (this) {
    Cue.HeardYou -> "Heard you."
    Cue.Working -> "Working on it."
    Cue.Done -> "Done."
    Cue.Switching -> "Switching to ${botName ?: "another bot"}."
    Cue.NeedsYesOrNo -> "Needs a yes or no."
    Cue.SwitchedToDirect -> "Switching to direct mode."
    Cue.NoSignal -> "No signal."
    // Two falling notes. No word in a caller's instruction can be this warning.
    Cue.DeliveryUncertain -> ""
    // T-312: a line held back because nothing said it was for a bot. A bot's name sends it.
    Cue.WhoFor -> "Who was that for?"
    Cue.RepeatRequest -> "Please repeat the request with the bot’s name."
}

/**
 * Why a call ended: [Burooj] tapped End call, [Idle] nothing was said to a bot for
 * [CallEngine.IDLE_END_MS], [Bye] he said goodbye (T-220).
 */
enum class EndReason { Burooj, Idle, Bye }
