package dev.burooj.cockpitradio.call

/**
 * Everything the call engine takes in (spec: Call engine). Each event carries [at], the time it
 * happened in milliseconds since the call started. Time is injected this way: the engine never
 * reads a clock, so a test can script any timeline.
 *
 * The types follow the spec's list. Rules exist today for the push-to-talk call in direct mode
 * (T-211); later tickets add rules for the rest, noted on each type, without reshaping them.
 */
sealed interface CallEvent {
    val at: Long

    /**
     * The call opened with [bot] in [mode]. Always the first event. [settings] are the Feel
     * settings it opens with; [roster] is every bot the call can move to (T-215 fills it in).
     */
    data class CallStarted(
        override val at: Long,
        val bot: CallBot,
        val mode: CallMode,
        val settings: CallSettings = CallSettings(),
        val roster: List<CallBot> = emptyList(),
    ) : CallEvent

    /** Burooj tapped the talk control on (pressed) or off (released). */
    data class TalkPressed(override val at: Long) : CallEvent
    data class TalkReleased(override val at: Long) : CallEvent

    /** Burooj tapped End call. */
    data class EndRequested(override val at: Long) : CallEvent

    /**
     * A stretch of speech the audio front heard and recognised. [startedAt] and [endedAt] say when
     * it was spoken; [at] is when its transcript was ready, which is later.
     * [ownVoice] is the own-voice check's answer (T-216 fills it in).
     */
    data class SpeechSegment(
        override val at: Long,
        val startedAt: Long,
        val endedAt: Long,
        val transcript: String,
        val ownVoice: OwnVoice = OwnVoice.Unchecked,
    ) : CallEvent

    /** The audio front's sign that Burooj's turn is over: the talk control was released and the
     *  last segment is transcribed (T-211), or Smart Turn heard the end (T-213). */
    data class EndOfTurn(override val at: Long) : CallEvent

    /** A wake phrase or command phrase was heard (T-213, T-220). */
    data class KeywordHit(override val at: Long, val keyword: Keyword) : CallEvent

    /** Playback of a [CallAction.Speak] or a cue changed state. */
    data class Playback(override val at: Long, val utteranceId: String, val state: PlaybackState) : CallEvent

    /** Something happened in a bot's run on the backend. */
    data class Run(override val at: Long, val event: RunEvent) : CallEvent

    /** The live voice did something (T-225). */
    data class LiveVoice(override val at: Long, val event: LiveVoiceEvent) : CallEvent

    /** The judge answered a [CallAction.AskJudge] (T-215). */
    data class JudgeAnswered(override val at: Long, val questionId: String, val answer: JudgeAnswer) : CallEvent

    /** The network came or went. */
    data class Connectivity(override val at: Long, val online: Boolean) : CallEvent

    /** Live mode became available or ran out of credit (T-225). */
    data class Credit(override val at: Long, val liveAvailable: Boolean) : CallEvent

    /** Burooj changed a Feel setting during the call (T-214). */
    data class SettingsChanged(override val at: Long, val settings: CallSettings) : CallEvent

    /** Time passed with nothing else happening, so timed rules (the idle end) can fire. */
    data class Tick(override val at: Long) : CallEvent
}

/** A bot as the call engine sees it: who it is, and the voice its replies are spoken in. */
data class CallBot(val id: String, val name: String, val voice: String = "")

enum class CallMode { Direct, Live }

enum class OwnVoice { Unchecked, Burooj, SomeoneElse }

enum class Keyword { WakePhrase, SendNow, HoldOn, ThatFeltOff }

enum class PlaybackState { Started, Finished, Stopped }

/** What a bot's run reports, as the call engine needs it (spec: backend run events). */
sealed interface RunEvent {
    val botId: String

    /** The backend started a turn for the message the call sent as [clientTurnId]. */
    data class TurnStarted(override val botId: String, val turnId: String, val clientTurnId: String?) : RunEvent

    /** A bot message in [turnId] now reads [text] in full; [complete] once it won't change. */
    data class BotMessage(
        override val botId: String,
        val turnId: String?,
        val messageId: String,
        val text: String,
        val complete: Boolean,
    ) : RunEvent

    /** The bot started or finished a tool (T-222). */
    data class Tool(override val botId: String, val turnId: String?, val name: String, val finished: Boolean) : RunEvent

    /** The bot asks for approval or asks a question (T-218). */
    data class ApprovalRequested(override val botId: String, val requestId: String, val text: String) : RunEvent
    data class QuestionAsked(override val botId: String, val requestId: String, val text: String) : RunEvent

    /** The backend restarted, so any turn it was running is lost. */
    data class BackendRestarted(override val botId: String) : RunEvent

    /** The turn ended: `success`, `failure` or `cancelled`. */
    data class TurnCompleted(
        override val botId: String,
        val turnId: String?,
        val clientTurnId: String?,
        val outcome: String,
    ) : RunEvent
}

/** Live-voice events (T-225). Empty until live mode exists. */
sealed interface LiveVoiceEvent

/**
 * The Feel settings a call runs with (T-214 grows this). [cues] is the cues switch: off, the
 * engine emits no [CallAction.PlayCue].
 */
data class CallSettings(val cues: Boolean = true)
