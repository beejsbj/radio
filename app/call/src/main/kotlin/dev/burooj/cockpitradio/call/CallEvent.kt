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
     * The call opened with [bot] in [mode], with the Feel [settings]. Always the first event.
     * [roster] is every bot the call can move to (T-215), when it is known at the start.
     * [ownVoice] says Burooj has enrolled his voice, so the audio front checks every stretch of a
     * hands-free call against it and the own-voice gate runs (T-216). Without it, nothing changes.
     * [startedLocked] says the phone was locked when the call began (a wake phrase in the pocket, the side key
     * over the keyguard): such a call reads approvals and questions out but never answers one (T-218, T-293 gap 7).
     * Unknown counts as locked, so it is true unless the runtime saw the phone unlocked.
     */
    data class CallStarted(
        override val at: Long,
        val bot: CallBot,
        val mode: CallMode,
        val settings: CallSettings = CallSettings(),
        val roster: List<CallBot> = emptyList(),
        val ownVoice: Boolean = false,
        val startedLocked: Boolean = true,
        /** Enforce the app's enrolled hands-free policy in Direct, including after a Live refusal. */
        val protectDirect: Boolean = false,
        val liveReadTools: Set<String> = emptySet(),
    ) : CallEvent

    /** The backend's bot list arrived: [bots] are the bots the call can move to from now on, each
     *  with its voice (T-215). [unsentHandOffIds] names only attempts the runtime
     *  revoked before admission while waiting for a missing bot's stream. */
    data class Roster(
        override val at: Long, val bots: List<CallBot>, val unsentHandOffIds: Set<String> = emptySet(),
    ) : CallEvent

    /** Burooj tapped the talk control on (pressed) or off (released). The runtime also reports an
     *  interruption (a phone call, another app's audio, a dead microphone) as a release. In a
     *  hands-free call only an interruption releases it, and a press then starts listening again. */
    data class TalkPressed(override val at: Long, val pressedAt: Long = at) : CallEvent
    data class TalkReleased(override val at: Long) : CallEvent

    /** Burooj tapped End call. */
    data class EndRequested(override val at: Long) : CallEvent

    /**
     * A stretch of speech the audio front heard and recognised. [startedAt] and [endedAt] say when
     * it was spoken; [at] is when its transcript was ready, which is later.
     * [ownVoice] is the own-voice check's answer on the stretch's audio (T-216): [OwnVoice.Unchecked]
     * when the call has no enrolled voice to check against.
     */
    data class SpeechSegment(
        override val at: Long,
        val startedAt: Long,
        val endedAt: Long,
        val transcript: String,
        val ownVoice: OwnVoice = OwnVoice.Unchecked,
    ) : CallEvent

    /** Push-to-talk: the talk control was released and the last segment is transcribed (T-211).
     *  Hands-free calls end turns by the engine's own rules instead (T-213). */
    data class EndOfTurn(override val at: Long) : CallEvent

    /**
     * Hands-free (T-213): the voice activity detector heard speech begin. The stretch it starts
     * ends with a [SpeechSegment], whose `endedAt` is where the pause after it began.
     */
    data class SpeechStarted(override val at: Long) : CallEvent

    /**
     * Hands-free (T-213): the turn model's verdict (Smart Turn v3) on the turn so far, judged from
     * how the speech sounds, for the pause that began at [pausedAt]. [complete] says Burooj
     * sounds finished; [probability] is the model's own score, kept for timings.
     */
    data class TurnModelVerdict(
        override val at: Long,
        val pausedAt: Long,
        val complete: Boolean,
        val probability: Float = if (complete) 1f else 0f,
    ) : CallEvent

    /** A wake phrase or command phrase was heard (T-213, T-220; "Radio, that felt off" is T-214's). */
    data class KeywordHit(override val at: Long, val keyword: Keyword) : CallEvent

    /** Playback of a [CallAction.Speak] or a cue changed state. When it stops ([PlaybackState.Finished]
     *  or [PlaybackState.Stopped]), [stalls] is how often the reply ran dry while playing, and for how
     *  long (T-310); null when the speaker didn't count, which is never read as none. */
    data class Playback(
        override val at: Long,
        val utteranceId: String,
        val state: PlaybackState,
        val stalls: Stalls? = null,
    ) : CallEvent

    /** Something happened in a bot's run on the backend. */
    data class Run(override val at: Long, val event: RunEvent) : CallEvent

    /** The live voice did something (T-225). */
    data class LiveVoice(override val at: Long, val event: LiveVoiceEvent) : CallEvent

    /** The judge answered a [CallAction.AskJudge] (T-215). */
    data class JudgeAnswered(override val at: Long, val questionId: String, val answer: JudgeAnswer) : CallEvent

    /** The network came or went. */
    data class Connectivity(override val at: Long, val online: Boolean) : CallEvent

    /** Live mode became available or ran out of credit (T-225). Only the debug cue script sends it today (T-219's
     *  `switched_to_direct`); a live session reports a refusal as [LiveVoiceEvent.Refused] instead. Kept for that
     *  script and the cue tests, which predate live mode. */
    data class Credit(override val at: Long, val liveAvailable: Boolean) : CallEvent

    /**
     * A cue started to sound ([sounding]) or stopped (T-219): the runtime reports it from the cue
     * player, once for each, including a cue that was cut short. The microphone is open while it
     * plays, so it may hear the cue as speech. [phrase] is what the cue says (empty if unknown): speech
     * that starts then and is only that phrase is the phone's own voice coming back, not Burooj's, and
     * command phrases heard then are ignored, unless said in speech that began before the cue.
     */
    data class CueSounding(
        override val at: Long,
        val sounding: Boolean,
        val phrase: String = "",
        /** A nonverbal cue can produce a noise detection, never a spoken command. */
        val tone: Boolean = false,
    ) : CallEvent

    /**
     * A phone call took the call's audio ([held]) or gave it back (T-273, T-220). While the call is held
     * nobody can be speaking to a bot, so the idle end ([CallEngine.IDLE_END_MS]) doesn't count that time.
     */
    data class PhoneHold(override val at: Long, val held: Boolean) : CallEvent

    /**
     * The phone locked or its screen went dark ([locked]), or it was unlocked again (T-345).
     * On a call that started unlocked, an eligible approval read while locked invites only a no.
     * A question read then needs the phone, as does every card on a call that started locked.
     */
    data class PhoneLocked(override val at: Long, val locked: Boolean) : CallEvent

    /** Burooj changed a Feel setting during the call (T-214). */
    data class SettingsChanged(override val at: Long, val settings: CallSettings) : CallEvent

    /** Time passed with nothing else happening, so timed rules (the idle end, the end of a
     *  pause) can fire. The engine asks for one with [CallAction.ScheduleTick]. Apply a
     *  [locked] change before the wake, without a separate pass that can release a card first. */
    data class Tick(override val at: Long, val locked: Boolean? = null) : CallEvent

    /**
     * What came of a [CallAction.StopBotTurn] for [botId]'s run [turnId] (T-313): the backend's stop route answered
     * [outcome]. The runtime reports every stop it sends; the engine acts only on a correction's.
     */
    data class TurnStopped(override val at: Long, val botId: String, val turnId: String, val outcome: TurnStopOutcome) : CallEvent
}

/**
 * What a stop did (T-313, over T-301's route): signalled the running run ([Stopping]), found it already over
 * ([AlreadyFinished]), or nothing known: refused, unreachable, or no answer in time ([Unknown]), so it may still go on.
 */
enum class TurnStopOutcome { Stopping, AlreadyFinished, Unknown }

/** A bot as the call engine sees it: who it is, and the voice its replies are spoken in. */
data class CallBot(val id: String, val name: String, val voice: String = "")

enum class CallMode { Direct, Live }

/**
 * The own-voice check's answer on a stretch of speech (T-216). [Unchecked]: the call checks no voice
 * (none is enrolled). [Unjudged]: it should have, and couldn't (too little audio, the model failed);
 * the gate treats that like [SomeoneElse], so it fails closed.
 */
enum class OwnVoice { Unchecked, Burooj, SomeoneElse, Unjudged }

enum class Keyword { WakePhrase, SendNow, HoldOn, ThatFeltOff }

enum class PlaybackState { Started, Finished, Stopped }

/** What a bot's run reports, as the call engine needs it (spec: backend run events). */
sealed interface RunEvent {
    val botId: String

    /** The hand-off's send returned a matching receipt. It may arrive after the run events. */
    data class HandOffAccepted(override val botId: String, val clientTurnId: String) : RunEvent

    /** The backend started a turn for the message the call sent as [clientTurnId]. */
    data class TurnStarted(override val botId: String, val turnId: String, val clientTurnId: String?) : RunEvent

    /** A bot message in [turnId] now reads [text] in full; [complete] once it won't change. */
    data class BotMessage(
        override val botId: String,
        val turnId: String?,
        val messageId: String,
        val text: String,
        val complete: Boolean,
        val seq: Long? = null,
    ) : RunEvent

    /** The bot withdrew a message, including any copy still waiting for playback. */
    data class MessageDeleted(override val botId: String, val messageId: String) : RunEvent

    /** The bot started or finished a tool (T-222). */
    data class Tool(override val botId: String, val turnId: String?, val name: String, val finished: Boolean) : RunEvent

    /**
     * The bot's run waits for Burooj's OK (T-218). [text] is what the bot wants to do, as words that follow
     * "Otto wants to" ("add 'buy cat food' to tududi", "run rm -r /tmp/x"; [SpokenApprovals.approvalWords]),
     * or empty when it can't be read out whole. [choices] are the answers the card takes (`once`, `deny`, …).
     */
    data class ApprovalRequested(
        override val botId: String,
        val requestId: String,
        val text: String,
        val choices: List<String> = listOf(SpokenApprovals.ONCE, SpokenApprovals.DENY),
        val turnId: String? = null,
        val clientTurnId: String? = null,
    ) : RunEvent

    /** The bot asks Burooj something (T-218). [choices] are the answers it takes; empty means any words.
     *  A [multiSelect] question takes several of them at once. */
    data class QuestionAsked(
        override val botId: String,
        val requestId: String,
        val text: String,
        val choices: List<String> = emptyList(),
        val multiSelect: Boolean = false,
        val turnId: String? = null,
        val clientTurnId: String? = null,
    ) : RunEvent

    /** An approval or question stopped waiting, however it ended (T-218): answered with [answer] (the approval's
     *  choice, `once` or `deny`, or the question's answer), here or on the phone; or expired, or its run ended,
     *  when [answer] is null. */
    data class CardClosed(override val botId: String, val requestId: String, val answer: String? = null) : RunEvent

    /** The backend didn't take the call's answer to [requestId] (T-218): Hermes Agent refused Radio as the one
     *  answering, the card had closed, or the answer couldn't be sent. Nothing was decided by voice. [locked]: the
     *  runtime sent nothing, because the phone was locked or its screen dark at the moment of the answer. */
    data class AnswerNotTaken(override val botId: String, val requestId: String, val locked: Boolean = false) : RunEvent

    /** The stream lost or could not decode evidence for a hand-off. The run itself can still be active. */
    data class ReplayGap(override val botId: String) : RunEvent

    /** The backend restarted, so any turn it was running is lost. */
    data class BackendRestarted(override val botId: String, val replayGap: Boolean = false) : RunEvent

    /** The turn ended. Only `success` confirms a result. A `provisional` reply may play in ordinary Direct. */
    data class TurnCompleted(
        override val botId: String,
        val turnId: String?,
        val clientTurnId: String?,
        val outcome: String,
        /** Sequence of the exact final reply corroborated by the destination, if any. */
        val verifiedResultSeq: Long? = null,
        /** Stream position of this finish, distinct from the reply it verifies. Local failures have none. */
        val seq: Long? = null,
    ) : RunEvent
}

/** What the live voice did (T-225), as the live session client reports it. */
sealed interface LiveVoiceEvent {
    /** Its reply's audio began to play ([started]), or the last of it finished or was cut. A hand-off report
     *  that a phone call or another app cut is still [unread]: the player reads it again, or Direct does. */
    data class Speaking(val started: Boolean, val unread: Boolean = false) : LiveVoiceEvent

    /** Talk cut the first audio write before any playback could be confirmed. */
    data object InterruptedBeforeStart : LiveVoiceEvent

    /** Only the local player can return the question or result it finished playing. */
    data class Said(
        val text: String, val readyAt: Long? = null, val turnId: String? = null,
        val localQuestion: LiveTurnRoute? = null, val localResult: PendingLiveResult? = null,
    ) : LiveVoiceEvent

    /** The provider refused, or the session failed: live mode is lost for this call. */
    data class Refused(val reason: LiveRefusal) : LiveVoiceEvent
}

/** Why live mode was lost (contract: `live_refused`'s reason). Each means: carry on in direct mode. */
enum class LiveRefusal { Credit, Quota, Key, Network }

/**
 * The Feel settings a call runs with. T-213 adds how turns end; the Feel page (T-214) exposes them.
 *
 * - [cues] (T-219): the cues switch. Off, the engine emits no [CallAction.PlayCue].
 * - [handsFree]: the gate opens when the call starts and the engine decides when each turn ends.
 *   Off, the call is push-to-talk (T-211).
 * - [endOfTurn]: how a hands-free turn ends. [EndOfTurnMethod.TurnModel] listens to how the
 *   speech sounds (Smart Turn v3); [EndOfTurnMethod.Pause] is the fallback, a fixed pause of
 *   [pauseMs] (the pause slider).
 * - [turnModelMaxPauseMs]: with the turn model, the longest pause it may keep a turn open for by
 *   saying the speech sounds unfinished. Past it the turn ends anyway, so a wrong "unfinished"
 *   never leaves Burooj waiting.
 * - [holdOnMaxMs]: after "hold on", the longest silence the turn stays open through.
 * - [gateQuietMs]: with an enrolled voice (T-216), how long a hands-free conversation may go quiet
 *   (no word from Burooj, no reply awaited or playing) before the gate closes and the next line
 *   must call a bot by name.
 * - [admission] and [withoutJudge] (T-312): with an enrolled voice, how a line that calls no bot by name is admitted,
 *   with the judge on and with it off. See [Admission] and [WithoutJudge].
 * - [bargeIn] (T-217): what Burooj's speech over a reply does in a hands-free call.
 */
data class CallSettings(
    val cues: Boolean = true,
    val handsFree: Boolean = false,
    val endOfTurn: EndOfTurnMethod = EndOfTurnMethod.TurnModel,
    val pauseMs: Long = 1_200,
    val turnModelMaxPauseMs: Long = 3_000,
    val holdOnMaxMs: Long = 30_000,
    val gateQuietMs: Long = 60_000,
    /** How the gate admits a line that names no bot while the judge is on (T-312). */
    val admission: Admission = Admission.Isolated,
    /** What the gate does with a line that names no bot when the call has no judge (T-312). */
    val withoutJudge: WithoutJudge = WithoutJudge.Open,
    val bargeIn: BargeInStyle = BargeInStyle.DuckThenJudge,
)

/**
 * How the gate admits a line of Burooj's that names no bot while the judge is on (T-312; glossary: Admission).
 * [Isolated], the default: the line waits for the judge's verdict, and reaches the bot only if it was for the bot, so an
 * aside never starts work; the cost is the judge's time on every such line. [Fast] (T-298): the line goes at once and the
 * judge watches; a verdict that it was for the room takes it back and stops its run, but a tool the run called first,
 * or an approval it asked for, has already happened. The backend can't run a turn without committing it.
 */
enum class Admission { Isolated, Fast }

/**
 * What the gate does with a line that names no bot when the call has no judge: its chain is off, which is the default
 * (T-312). The phone's own rules hear a name, never a turn to someone else, so without the judge only a name tells an
 * aside from a line for the bot. [Open], the default: such lines go to the bot, as before T-312; an aside reaches the
 * bot. [NameOnly]: only a line that calls the bot by name goes. [NameWhileBusy]: only a name goes while the bot is working
 * on one of the call's turns or speaking; otherwise lines go.
 */
enum class WithoutJudge { Open, NameOnly, NameWhileBusy }

enum class EndOfTurnMethod { TurnModel, Pause }

/**
 * Barge-in styles (T-217; the Feel page's switch). [DuckThenJudge]: the reply ducks the moment Burooj speaks, then
 * the judge decides: "stop" cuts it and listens, "mm-hm" or another voice restores it. [StopAtOnce]: any speech over a
 * reply cuts it, with no judge (the TV too). [Off]: speech over a reply is ignored, as before T-217.
 */
enum class BargeInStyle { DuckThenJudge, StopAtOnce, Off }
