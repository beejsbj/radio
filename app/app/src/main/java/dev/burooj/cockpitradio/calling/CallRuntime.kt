package dev.burooj.cockpitradio.calling

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.backend.LiveLine
import dev.burooj.cockpitradio.backend.LiveCodec
import dev.burooj.cockpitradio.backend.LiveSpeaker
import dev.burooj.cockpitradio.backend.LiveUnavailableReason
import dev.burooj.cockpitradio.backend.TurnStop
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.AddressingRules
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.CallStatus
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.Keyword
import dev.burooj.cockpitradio.call.TurnStopOutcome
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.LiveTurnRoute
import dev.burooj.cockpitradio.call.PendingLiveResult
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.Stalls
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.SpokenApprovals
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.call.phrase
import dev.burooj.cockpitradio.cues.CueCatalog
import dev.burooj.cockpitradio.cues.CueLibrary
import dev.burooj.cockpitradio.cues.CuePermit
import dev.burooj.cockpitradio.cues.prepareClips
import dev.burooj.cockpitradio.feel.ModeChoice
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.AudioInput
import dev.burooj.cockpitradio.voice.CallVoice
import dev.burooj.cockpitradio.voice.CapturePermit
import dev.burooj.cockpitradio.voice.OwnVoiceProfile
import dev.burooj.cockpitradio.voice.SpeechTuning
import dev.burooj.cockpitradio.voice.SpokenTiming
import dev.burooj.cockpitradio.voice.SpeechModelStore
import dev.burooj.cockpitradio.voice.TurnModel
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.voice.VoiceFront
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** A screen annotation only. Never included in the caller's words or spoken as a reply. */
enum class DirectNotice(val label: String) {
    ReceiptMissing("No delivery receipt. Check before repeating the request."),
    Unconfirmed("It may have run. Check before repeating."),
    NotSent("Not sent"),
    NoAnswer("No answer"),
    LateReply("Reply arrived late. Check before repeating."),
}

/** What the call screen shows. */
data class CallUiState(
    val botId: String,
    val botName: String,
    val mode: CallMode = CallMode.Direct,
    val phase: CallPhase = CallPhase.Preparing(0),
    val gateOpen: Boolean = false,
    val handsFree: Boolean = false,
    val lines: List<TranscriptLine> = emptyList(),
    val problem: String? = null,
    /** Each bot's name by id, for the transcript's bot lines once the call can move (T-215). */
    val botNames: Map<String, String> = emptyMap(),
    /** A phone call has the audio (T-273): the call is on hold until it ends. For the screen only (T-289). */
    val held: Boolean = false,
    /** What the live voice is called, from the backend's live credential (T-225); null outside live mode. */
    val liveName: String? = null,
    val feedbackStatus: String? = null,
    internal val feedbackMarkId: String? = null,
    internal val directNotices: Map<String, DirectNotice> = emptyMap(),
    internal val unansweredName: String? = null,
) {
    internal fun noticeFor(line: TranscriptLine): String? = line.directRequestId?.let { directNotices[it]?.label }

    // Check the ID inside the StateFlow update. A newer mark can win while an upload returns.
    internal fun receiptFor(id: String, message: String): CallUiState =
        if (feedbackMarkId == id) copy(feedbackStatus = message) else this
}

sealed interface CallPhase {
    /** Getting the speech models ready; [percent] of the download. It carries on if the call ends. */
    data class Preparing(val percent: Int) : CallPhase
    /** Waiting for approval or an unmetered network. [paused] means the network changed during a download. */
    data class NeedsDownloadConsent(
        val megabytes: Long, val mobile: Boolean, val paused: Boolean = false, internal val promptId: Long = 0,
    ) : CallPhase
    /** The speech models couldn't be fetched or loaded (the problem says why): this call has no voice. */
    data object VoiceFailed : CallPhase
    /** The voice is ready but the bot's stream hasn't opened yet. */
    data object Connecting : CallPhase
    data object Ready : CallPhase
    data object Listening : CallPhase
    data object Recognising : CallPhase
    data object Waiting : CallPhase
    data object Speaking : CallPhase
    /** The bot didn't answer the last turn. The request may still have reached it. */
    data object NoAnswer : CallPhase
    /** The own-voice gate closed (T-216): only a line that calls a bot by name goes now. */
    data object GateClosed : CallPhase
    data object Ended : CallPhase
}

/**
 * One call, running: the [CallEngine] wired to its adapters. Events from the screen, the audio
 * front and the bot's stream are stamped with the call's elapsed time and fed to the engine one at
 * a time on one serial queue; the engine's actions go to the audio front, the backend and the
 * screen. The screen's phase is derived from [CallEngine.status] after every event, so it can't
 * drift from what the engine believes.
 *
 * [settings] say whether the call is hands-free (T-213, the default) or push-to-talk, and how
 * turns end. [input], for debug proofs only, makes an audio source to use in place of the
 * microphone. With [dryRun] (debug proofs only) turns are timed and logged but never sent to the bot.
 *
 * Switching bots (T-215): the call learns the backend's bot list, each bot with its voice for this
 * [voiceEngine], and the engine may move the call to one of them. [judge] answers the engine's
 * questions: the plugin's chain, or the phone's rules when that fails. Once the call has moved to a
 * bot, it follows that bot's stream too, so the bot's replies reach the engine.
 *
 * Feel feedback (T-214): "Radio, that felt off" goes to the backend's feedback intake as it is said,
 * and the call's turn timings when it ends ([CallFeedback]); not in a dry run unless a proof asks. [endedCall] says
 * what the after-call tap is about.
 *
 * Live mode (T-225): with [modeChoice] Auto or Live (never in a [dryRun]), the call asks the backend for a
 * short-lived live credential as it starts and, given one, starts in live mode with a [LiveSession]: Burooj's
 * admitted turns go to the live voice as text, and each exchange is kept in Radio's own conversation. Without one,
 * Auto starts in direct mode quietly; Live starts in live mode and is told at once that the live voice refused,
 * so the engine moves to direct mode with its cue. A refusal mid-call does the same, between turns.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallRuntime(
    private val context: Context,
    private val backend: Backend,
    private val bot: CallBot,
    private val onEnded: () -> Unit,
    private val voiceEngine: VoiceEngine = VoiceEngine.Default,
    private val settings: CallSettings = CallSettings(handsFree = true),
    input: ((clock: () -> Long, endCall: () -> Unit) -> AudioInput)? = null,
    private val dryRun: Boolean = false,
    private val judge: Judge = callJudge(backend) { Log.i(TAG, it) },
    /** Debug proofs only: send the call's feedback even in a [dryRun] (T-214's marker proof). */
    feedbackInDryRun: Boolean = false,
    /** Burooj's voice print, when he has enrolled (T-216): a hands-free call then runs the own-voice gate. */
    private val ownVoice: OwnVoiceProfile? = null,
    /** Debug proofs only: in a [dryRun], the bot answers every turn with this, a second later (T-217's barge-in proofs). */
    private val proofReply: String? = null,
    /** The Feel page's mode switch (T-225): direct unless Burooj chose otherwise. */
    private val modeChoice: ModeChoice = ModeChoice.Direct,
    /** Makes the call's live session; tests give a scripted one. */
    private val liveSessions: (LiveCredential, LiveSession.Listener) -> LiveSession = { credential, listener ->
        LiveSession(credential, LiveTrackPlayer(), listener, log = { Log.i(TAG, it) })
    },
    /** The phone was locked when the call started (T-218): it answers no approval or question by voice. Unknown is locked. */
    val startedLocked: Boolean = true,
    /** The lock check at answer time. Only an approval denial on a call started unlocked can pass while locked. */
    private val lockedNow: () -> Boolean = { CallService.phoneLocked(context) },
    /** Makes the call's audio front around the runtime's own listener. Null, always outside tests: the real
     *  [VoiceFront]. Tests give a stand-in ([CallVoice]), so a whole runtime runs with no native speech library, and
     *  drive the listener as the microphone and the speaker would (T-345; `CallRuntimeHarness` in the tests). */
    voiceFront: ((VoiceFront.Listener) -> CallVoice)? = null,
    private val feedback: FeedbackDelivery? = null,
    private val feedbackPairing: String? = null,
    hasCallAudio: Boolean = false,
    /** Telecom has registered this call and holds its audio focus (T-277). Read at each reading: it can stop mid-call. */
    private val telecomOwnsAudio: () -> Boolean = { false },
    private val waitForTick: suspend (Long) -> Unit = { delay(it) },
) {
    private val radio = RadioSettings.of(context)

    /** The settings the engine has now: [settings] with the cues switch as it stands. Serial queue only. */
    private var callSettings = startingSettings(settings, radio)
    private var cuePermit = radio.cuePermit()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Sends Burooj's turns. Ending the call does not cancel it, so a turn sent as the call ends
     *  (the engine sends held turns on End call) still reaches its bot; the backend's own
     *  timeouts bound it. */
    private val sends = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val liveExchanges = LiveExchangeSender(sends, backend) { count ->
        Log.w(TAG, "live: exchange unconfirmed, lines=$count")
    }
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val startedAt = SystemClock.elapsedRealtime()
    private fun now(): Long = SystemClock.elapsedRealtime() - startedAt

    /** When the front last heard speech begin, for the barge-in's duck latency (T-217). */
    @Volatile private var speechStartedAt = 0L

    private val callId = "c_" + UUID.randomUUID().toString().replace("-", "").take(12)
    // Accessed on the serial queue. Only the connection check crosses to the send worker.
    private val followed = mutableMapOf<String, BotStreamFollower>()
    // A cancellation can withdraw an ordinary Direct request only until the stream admits it.
    private val waitingDirect = mutableMapOf<String, CallAction.SendVoiceTurn>()
    private val engine = CallEngine(callId, withdrawUnsentDirect = { waitingDirect.remove(it) != null }) { id ->
        followed[id]?.correctionPermit()
    }
    private val feel = CallFeedback(callId, voiceEngine, System.currentTimeMillis() - (SystemClock.elapsedRealtime() - startedAt))
    private var receiptJob: Job? = null
    private val sendsFeedback = !dryRun || feedbackInDryRun
    private val feedbackConnection = FeedbackConnection(::now)
    private val cardAnswers = CardAnswers(backend, startedLocked, lockedNow, dryRun, sends, ::now, ::post) { Log.i(TAG, it) }

    /** The lock state as the engine knows it (T-345): a card read while it is locked says it is on the phone. */
    private val lockChanges = LockChanges(startedLocked, lockedNow)

    private val _state = MutableStateFlow(CallUiState(bot.id, bot.name, handsFree = settings.handsFree))
    private val feedbackWords = FeedbackWords(feel) { _state.value.mode }
    val state: StateFlow<CallUiState> = _state.asStateFlow()

    // Touched only on the serial queue.
    private var ended = false
    private var voiceReady = false
    private var streamOpen = false
    private var preparing: CallPhase = CallPhase.Preparing(0)
    private var downloadConsent: CompletableDeferred<Unit>? = null
    private var downloadPromptId = 0L
    // Hands-free: the engine opened the gate before the voice was ready; open it once it is.
    private var gateWanted = false
    // Only this turn owns the header. Every Direct request keeps its own transcript notice.
    private var directTurn: String? = null
    private var directProblem: String? = null
    // Admission, End and a missing recipient compete for each id under the same lock.
    // Once admitted, a POST may already have reached the bot and cannot be recalled.
    private val waitingForStream = mutableMapOf<String, CallBot>()
    // The live voice, while the call is in live mode (T-225).
    @Volatile private var live: LiveSession? = null
    // Only the serial queue touches a switch. Identity also distinguishes Rose -> Otto -> Rose.
    private class LiveSwitch(val to: CallBot) {
        val waiting = mutableListOf<(LiveSession) -> Unit>()
    }
    private var pendingSwitch: LiveSwitch? = null
    // Whether the engine has the call yet, and whether it was ended before then (live mode's start waits).
    private var begun = false
    private var endWanted = false
    private val endedEarly = CompletableDeferred<Unit>()

    private val audioInput: AudioInput? = input?.invoke(::now) { end() }

    /** What each cue key says, filled as cues are asked for: the engine needs the words of a cue that sounds. */
    private val cuePhrases = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Bumped when the speech models arrive, so the cues are prepared again. */
    private val cuesRefresh = MutableStateFlow(0)

    /** [System.nanoTime] when the event being handled was received: where a cue's latency starts. */
    private var eventNs = 0L

    /** The own-voice gate runs in hands-free calls only, once Burooj has enrolled (T-216). */
    private val checksVoice = ownVoice != null && settings.handsFree

    private val voiceListener = object : VoiceFront.Listener {
        // A late progress report cannot replace a consent prompt or a load failure.
        override fun onModelsProgress(percent: Int) = serially {
            if (preparing is CallPhase.Preparing) preparing = CallPhase.Preparing(percent)
        }

        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean): Boolean = false

        override suspend fun awaitDownloadDecision(
            consent: SpeechModelStore.Consent, paused: Boolean, awaitUnmetered: suspend () -> Unit,
        ): VoiceFront.DownloadDecision = askDownload(consent, paused, awaitUnmetered)

        override fun onReady() = serially {
            voiceReady = true
            if (gateWanted) openVoiceGate()
            // The models are here now: render any cue that was waiting for them.
            cuesRefresh.update { it + 1 }
        }
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) =
            post { CallEvent.SpeechSegment(now(), startedAt, endedAt, transcript) }
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String, ownVoice: OwnVoice) =
            post { CallEvent.SpeechSegment(now(), startedAt, endedAt, transcript, ownVoice) }
        override fun onEndOfTurn() = post { CallEvent.EndOfTurn(now()) }
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) =
            onPlayback(utteranceId, started, finished, null)
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean, stalls: Stalls?) {
            // Stamped when the front reports it, not when the queue gets to it: first audio is Feel's answer clock (T-310).
            val at = now()
            val playback = when {
                started -> PlaybackState.Started
                finished -> PlaybackState.Finished
                else -> PlaybackState.Stopped
            }
            post { CallEvent.Playback(at, utteranceId, playback, stalls) }
        }
        override fun onInterrupted(reason: String) = onInterrupted(reason) { true }
        override fun onInterrupted(reason: String, current: () -> Boolean) {
            post {
                if (!current()) return@post null
                _state.update { it.copy(problem = reason) }
                interruption(settings.handsFree, engine.status, now())
            }
        }
        override fun onProblem(message: String) = _state.update { it.copy(problem = message) }
        override fun onModelsFailed(message: String) {
            _state.update { it.copy(problem = message) }
            serially { preparing = CallPhase.VoiceFailed }
        }
        override fun onSpeechStarted(at: Long) {
            voice.cues.speechStarted()
            speechStartedAt = at
            post { CallEvent.SpeechStarted(at) }
        }
        override fun onTurnModel(pausedAt: Long, probability: Float) = post {
            CallEvent.TurnModelVerdict(now(), pausedAt, complete = probability >= TurnModel.THRESHOLD, probability = probability)
        }
        override fun onKeyword(at: Long, keyword: Keyword) = post { CallEvent.KeywordHit(at, keyword) }
        // Stamped here, as the speech detector stamps what it hears, not when the queue gets to it.
        override fun onCueSounding(sounding: Boolean, label: String) {
            val at = now()
            val tone = label == CueCatalog.key(Cue.DeliveryUncertain)
            post { CallEvent.CueSounding(at, sounding, cuePhrases[label].orEmpty(), tone) }
        }
    }

    private val voice: CallVoice = voiceFront?.invoke(voiceListener) ?: VoiceFront(context.applicationContext, scope, ::now, voiceListener,
        engine = voiceEngine, handsFree = settings.handsFree, input = audioInput, playback = CallAudio.PLAYBACK,
        ownVoice = ownVoice.takeIf { checksVoice }, watchPhoneCalls = !hasCallAudio, callFocus = ::callFocus)

    /** Whether this call has the audio, when Telecom holds focus for it. Null: Radio asks Android itself. */
    private fun callFocus(): Boolean? = if (telecomOwnsAudio()) !phoneHeld else null

    fun start() {
        // Preparation dispatches model IO separately. Queue consent and the next download start with End.
        scope.launch(serial) { voice.prepare() }
        // The money guard: Direct, the default, and a dry run never ask for a live credential ([LiveStart.asks]).
        if (!LiveStart.asks(modeChoice, dryRun)) begin(CallMode.Direct, null) else scope.launch { beginLive() }
    }

    /** Live mode's start (T-225): a credential and a session, or direct mode as [modeChoice] says ([LiveStart]). */
    private suspend fun beginLive() {
        when (val outcome = LiveStart({ backend.liveCredential(bot.id) }).start(modeChoice, dryRun, endedEarly)) {
            is LiveStart.Outcome.Live -> {
                Log.i(TAG, "live: credential in hand")
                serially {
                    if (ended) return@serially
                    live = liveSessions(outcome.credential, liveEvents).also { it.clock = ::now; it.open() }
                    _state.update { it.copy(liveName = outcome.credential.personaName) }
                }
                begin(CallMode.Live, null, outcome.credential.readTools)
            }
            is LiveStart.Outcome.LiveRefused -> {
                Log.i(TAG, "live: unavailable (${outcome.reason.name.lowercase()}), choice=live")
                // Chosen outright: the call says it couldn't, as a call that loses live mode does.
                _state.update { it.copy(problem = "Live mode isn't available (${outcome.reason.name.lowercase()}): direct mode.") }
                begin(CallMode.Live, outcome.reason)
            }
            is LiveStart.Outcome.Direct -> {
                Log.i(TAG, "live: unavailable (${outcome.refused?.name?.lowercase()}), choice=auto")
                begin(CallMode.Direct, null)
            }
            // Burooj ended the call while it waited: it never begins.
            LiveStart.Outcome.Ended -> serially { finish() }
        }
    }

    // The player may already be on its next reply while the engine still hears this one.
    private var stopLivePlayback: (() -> Unit)? = null

    /** Cuts what Live is saying on a Telecom call, as losing focus does on any other ([holdBegan]). */
    @Volatile private var interruptLive: (() -> Unit)? = null

    /** What the live session tells the engine, stamped as it happens. */
    private val liveEvents = object : LiveSession.Listener {
        override fun requestFocus(duck: (Boolean) -> Unit, interrupt: () -> Unit): AutoCloseable? {
            callFocus()?.let { granted ->
                if (!granted) return null
                interruptLive = interrupt
                return AutoCloseable { interruptLive = null }
            }
            val audio = context.getSystemService(AudioManager::class.java) ?: return null
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(CallAudio.PLAYBACK)
                .setWillPauseWhenDucked(true) // Ask for the callback, including for a local confirmation.
                .setOnAudioFocusChangeListener { change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> interrupt()
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck(true)
                        AudioManager.AUDIOFOCUS_GAIN -> duck(false)
                    }
                }.build()
            if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
            voice.cues.liveHasFocus = true
            return AutoCloseable {
                voice.cues.liveHasFocus = false
                audio.abandonAudioFocusRequest(request)
            }
        }

        override fun onSpeaking(stop: (() -> Unit)?) {
            val at = now()
            post {
                stopLivePlayback = stop
                CallEvent.LiveVoice(at, LiveVoiceEvent.Speaking(stop != null))
            }
        }
        override fun onReportUnread() {
            val at = now()
            post {
                stopLivePlayback = null
                CallEvent.LiveVoice(at, LiveVoiceEvent.Speaking(started = false, unread = true))
            }
        }
        override fun onInterruptedBeforeStart() = liveEvent(LiveVoiceEvent.InterruptedBeforeStart)
        override fun onSaid(text: String) = liveEvent(LiveVoiceEvent.Said(text))
        override fun onSaidAt(text: String, readyAt: Long, turnId: String?) =
            liveEvent(LiveVoiceEvent.Said(text, readyAt, turnId))
        override suspend fun renderLocalSpeech(text: String) =
            CueLibrary.renderLocalSpeech(context, voiceEngine, radio.cueVoice.value, text, LiveProtocol.SAMPLE_RATE,
                voice::synthesizeReading)
        override fun onResultPlayed(result: PendingLiveResult, readyAt: Long, turnId: String?) =
            liveEvent(LiveVoiceEvent.Said(result.reading, readyAt, turnId, localResult = result))
        override fun onQuestionPlayed(route: LiveTurnRoute) =
            liveEvent(LiveVoiceEvent.Said(checkNotNull(route.question), localQuestion = route))
        override fun onRefused(reason: LiveRefusal) = liveEvent(LiveVoiceEvent.Refused(reason))
        override fun onToolCall(callId: String, name: String, arguments: String) = liveTool(callId, name, arguments)
    }

    private fun liveEvent(event: LiveVoiceEvent) {
        val at = now()
        post { CallEvent.LiveVoice(at, event) }
    }

    /**
     * The live voice calls a read tool (T-226): the backend runs it, and its output goes back to the session that
     * asked. Read only, so a dry run runs it too. A failure goes back as an error, so the live voice says it
     * couldn't look, rather than waiting. Logs the elapsed time and failure class only.
     */
    private fun liveTool(callId: String, name: String, arguments: String) {
        // The plugin checks configuration and arguments too. Provider-supplied names must
        // never select an arbitrary route, including one added by a future backend.
        if (name !in LIVE_READS) {
            serially { live?.toolResult(callId, """{"error":"tool_not_allowed"}""") }
            return
        }
        sends.launch {
            val started = SystemClock.elapsedRealtime()
            val output = try {
                backend.liveTool(name, arguments)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "live: tool failed (${e::class.simpleName})")
                """{"error":"tool_failed"}"""
            }
            Log.i(TAG, "live: tool ms=${SystemClock.elapsedRealtime() - started}")
            serially { live?.toolResult(callId, output) }
        }
    }

    /**
     * The call moved to [to] in live mode (T-226): the live voice is told silently who the call is with now, with that
     * bot's memory summary, since its prompt carried only the first bot's. Without a summary, it still hears who.
     * Logs counts only.
     */
    private fun tellLiveVoiceOfSwitch(to: CallBot) {
        pendingSwitch?.let { releaseSwitch(it, null) }
        val request = LiveSwitch(to)
        pendingSwitch = request
        scope.launch {
            delay(1_500)
            serially { releaseSwitch(request, null) }
        }
        scope.launch(Dispatchers.IO) {
            val summary = try {
                backend.memorySummary(to.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "live: no summary for the switch (${e::class.simpleName})")
                null
            }
            serially { releaseSwitch(request, summary) }
        }
    }

    private fun releaseSwitch(request: LiveSwitch, summary: String?) {
        if (pendingSwitch !== request) return
        pendingSwitch = null
        val session = live ?: return
        session.switchedTo(LiveCodec.switchedTo(request.to.name, summary))
        request.waiting.forEach { send -> send(session) }
        request.waiting.clear()
    }

    private fun sendLive(send: (LiveSession) -> Unit) {
        val request = pendingSwitch
        if (request != null) request.waiting += send else live?.let(send)
    }

    /** Start the call in [mode]; with [refused], live mode is lost from the start. */
    private fun begin(mode: CallMode, refused: LiveRefusal?, readTools: Set<String> = emptySet()) {
        _state.update { it.copy(mode = mode) }
        post {
            begun = true
            if (sendsFeedback && feedback != null && checksVoice)
                feedbackConnection.start(context.getSystemService(ConnectivityManager::class.java))
            callStarted(now(), bot, mode, callSettings, ownVoice = checksVoice, startedLocked = startedLocked)
                .copy(liveReadTools = readTools)
        }
        // The phone may already have taken the audio while the credential was being fetched.
        post { if (phoneHeld) CallEvent.PhoneHold(now(), held = true) else null }
        if (refused != null) post { CallEvent.LiveVoice(now(), LiveVoiceEvent.Refused(refused)) }
        post { if (endWanted) CallEvent.EndRequested(now()) else null }
        scope.launch { learnRoster() }
        // Cues are prepared at the start, again when the voice or the backend's bot list changes, and
        // when the models arrive; the voice is the one that came with the change, never a stale read.
        scope.launch {
            combine(radio.cueVoice, radio.bots, cuesRefresh) { cueVoice, _, _ -> cueVoice }.collectLatest { prepareCues(it) }
        }
        scope.launch {
            radio.cueChanges.collect { next ->
                dispatchEvent {
                    // Clear the engine's deferred sounds before adopting a fresh permit,
                    // even if the observer saw on -> on. Only the cues switch changes.
                    if (cuePermit !== next) updateCues(false)
                    cuePermit = next
                    updateCues(next != null)
                }
            }
        }
        if (!dryRun) serially { follow(bot.id) }
        scope.launch {
            // Timed rules (no answer, a lost end of turn) need time to pass in the engine.
            while (isActive) {
                waitForTick(TICK_MS)
                postTick()
            }
        }
    }

    /**
     * The talk control, decided on the queue. Push-to-talk: off if it is on, on if it is off, from
     * the engine. Hands-free: send the turn now, or, if the microphone isn't running (permission
     * came after the call started), start it again. After an interruption the engine has shut
     * the gate, and the press opens it again.
     */
    fun talk(pressedAtElapsed: Long = SystemClock.elapsedRealtime()) {
        // A press during a phone call must not become a fresh recording when the queue catches up.
        if (phoneHeld) return
        // The press can wait for the service as well as on our own queue.
        // A press for a retired call cannot open the next call's microphone.
        if (pressedAtElapsed !in startedAt..SystemClock.elapsedRealtime()) return
        val pressedAt = pressedAtElapsed - startedAt
        post {
            when {
                phoneHeld -> null
                !settings.handsFree -> if (engine.status.talking) CallEvent.TalkReleased(now()) else CallEvent.TalkPressed(now())
                voiceReady && gateWanted && !voice.isListening -> null.also { openVoiceGate() }
                else -> CallEvent.TalkPressed(now(), pressedAt)
            }
        }
    }

    /** How replies are rendered, and how each one went (T-231). */
    var speechTuning: SpeechTuning
        get() = voice.tuning
        set(value) { voice.tuning = value }
    val spoken: SharedFlow<SpokenTiming> get() = voice.spoken

    /**
     * Speak [text] as if it were the bot's reply, without a turn. For the speech probe in debug
     * builds (T-231), which times replies on a locked phone without the microphone or the bot.
     */
    fun speakForProbe(utteranceId: String, text: String) = serially { perform(CallAction.Speak(utteranceId, text, bot.voice)) }

    /** Burooj agreed to this prompt's download on a metered network. */
    fun allowDownload(prompt: CallPhase.NeedsDownloadConsent) = serially {
        if (preparing === prompt && !ended && !endWanted) {
            downloadConsent?.complete(Unit)
        }
    }

    /** End the call. Before it has begun (live mode waits for its credential), once it begins. */
    fun end() = post {
        if (begun) CallEvent.EndRequested(now()) else null.also {
            endWanted = true
            // Live mode's start stops waiting for its credential (PR #36 round 2).
            endedEarly.complete(Unit)
        }
    }

    /** The bots whose switching cues to have: those last seen on the backend's list, and this call's own. */
    private fun cueBots(): List<CueCatalog.Named> =
        (radio.knownBots() + CueCatalog.Named(bot.id, bot.name)).distinctBy { it.id }

    /**
     * Have the cues for [voice] in memory: those already rendered at once, then whatever was
     * missing once rendered. Off the audio path; a cue not ready when it falls due is skipped.
     */
    private suspend fun prepareCues(cueVoice: String) {
        val bots = cueBots()
        try {
            prepareClips(
                load = { CueLibrary.load(context, cueVoice, bots) },
                render = { CueLibrary.ensureRendered(context, cueVoice, bots) },
                publish = voice.cues::setClips,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "rendering the cues failed: ${e.message}")
        }
    }

    /**
     * Debug builds only (see [DebugCueEvents]): fire [name]'s event into a fresh engine and play the
     * cue it gives, through this call's audio. [receivedNs] is when the intent arrived.
     */
    fun fireDebugCue(name: String, to: CallBot, receivedNs: Long) {
        if (!BuildConfig.DEBUG) return
        scope.launch(serial) {
            val script = DebugCueEvents.script(name, bot, to, CallSettings(cues = radio.cuesEnabled.value))
            if (script == null) {
                Log.w(TAG, "debug_cue event=$name result=unknown_event")
                return@launch
            }
            val engine = CallEngine("dbg")
            script.before.forEach { engine.handle(it) }
            val cues = engine.handle(script.event).filterIsInstance<CallAction.PlayCue>().filter { it.cue == script.measured }
            Log.i(TAG, "debug_cue event=$name received_ns=$receivedNs cues=${cues.map { it.cue }}")
            for (cue in cues) {
                // The scripted request belongs to the isolated engine. It has no row in this call.
                val measured = if (cue.cue == Cue.DeliveryUncertain) cue.copy(warningFor = null) else cue
                playCue(measured, receivedNs, radio.cuePermit())
            }
        }
    }

    private fun updateCues(on: Boolean) {
        val changed = settingsWithCues(callSettings, on) ?: return
        callSettings = changed
        handle(CallEvent.SettingsChanged(now(), changed))
    }

    private fun playCue(action: CallAction.PlayCue, receivedNs: Long, permit: CuePermit? = cuePermit) {
        val key = CueCatalog.key(action.cue, action.bot?.id)
        cuePhrases[key] = action.cue.phrase(action.bot?.name)
        val id = action.warningFor
        voice.cues.play(key, key, receivedNs, permit ?: return, waitForQuiet = id != null) {
            id == null || when (_state.value.directNotices[id]) {
                DirectNotice.Unconfirmed, DirectNotice.ReceiptMissing -> action.cue == Cue.DeliveryUncertain
                DirectNotice.NotSent, DirectNotice.NoAnswer -> action.cue == Cue.NoSignal
                else -> false
            }
        }
    }

    /** Whether a phone call holds this call now: set at once, ahead of the serial queue, so a test can see it. */
    @Volatile private var capture = CapturePermit()
    val phoneHeld: Boolean get() = capture.held

    /** A phone call that held this one has ended (T-273): pick up where it was ([afterHold]). */
    fun resumeAfterHold() {
        if (phoneHeld) capture = CapturePermit()
        voice.cues.release()
        _state.update { it.copy(held = false) }
        // The idle end stops counting while a phone call holds the call (PR #8, round 3).
        post { CallEvent.PhoneHold(now(), held = false) }
        post {
            if (!begun || phoneHeld || ended || endWanted) return@post null
            // The engine can have an open gate without a running microphone. A phone call
            // during prepare() never interrupted capture, so pressing Talk would send a turn.
            if (settings.handsFree && engine.micOpen && gateWanted && voiceReady && !voice.isListening) {
                openVoiceGate()
            }
            afterHold(settings.handsFree, engine.micOpen, now())
        }
    }

    /** A phone call took this call's audio: the idle end stops counting until [resumeAfterHold]. */
    fun holdBegan() {
        capture.hold()
        // A cut can report quiet immediately. Queue the hold first so it cannot release a card.
        // begin() supplies the initial hold after CallStarted if it came before startup.
        post { if (begun) CallEvent.PhoneHold(now(), held = true) else null }
        // Telecom takes no focus from Radio, so a report must be cut here to be read again from its start.
        interruptLive?.invoke()
        live?.phoneHold(true) // stop buffered audio without waiting for the serial queue
        voice.cues.hold()
        voice.stopPlayback()
        _state.update { it.copy(held = true) }
        // Retire an active microphone before the queued return, even if its blocking read
        // hasn't failed yet. A late error belongs only to that recorder.
        post { if (begun && voiceReady) interruption(settings.handsFree, engine.status, now()) else null }
    }

    /** Waits for a tap or an unmetered network (T-258). End cancels both with the call. */
    private suspend fun askDownload(
        consent: SpeechModelStore.Consent, paused: Boolean, awaitUnmetered: suspend () -> Unit,
    ): VoiceFront.DownloadDecision = withContext(serial) {
        if (ended || endWanted) return@withContext VoiceFront.DownloadDecision.Declined
        val answer = CompletableDeferred<Unit>()
        downloadConsent = answer
        preparing = CallPhase.NeedsDownloadConsent(
            (consent.bytes + 999_999) / 1_000_000, consent.mobile, paused, ++downloadPromptId,
        )
        refresh()
        val unmetered = async(Dispatchers.IO) { awaitUnmetered() }
        try {
            val decision = select {
                answer.onAwait { VoiceFront.DownloadDecision.Approved }
                unmetered.onAwait { VoiceFront.DownloadDecision.Unmetered }
            }
            if (endWanted) VoiceFront.DownloadDecision.Declined else decision
        } finally {
            unmetered.cancel()
            downloadConsent = null
            preparing = CallPhase.Preparing(0)
            refresh()
        }
    }

    /** Run [block] on the serial queue, then refresh the screen from the engine. */
    private fun serially(block: () -> Unit) {
        scope.launch(serial) {
            block()
            refresh()
        }
    }

    /** Feed the engine the event [make] returns (none for null), on the serial queue. */
    private fun post(make: () -> CallEvent?) = dispatchEvent { handle(make()) }

    /** A deadline can release a card between polls. Sample on the same serial queue
     *  as the wake, so a delayed dispatch never carries a stale lock observation. */
    private fun postTick() = post { CallEvent.Tick(now(), lockChanges.next()) }

    private fun beginPlayback(action: CallAction.Speak): Boolean {
        if (!action.requiresUnlockedPhone || !lockedNow()) return action.beginPlayback()
        // Do not take the first frame. The engine can now withdraw the
        // invitation and select the locked wording if the card still exists.
        post { lockChanges.next(locked = true)?.let { CallEvent.PhoneLocked(now(), it) } }
        return false
    }

    private fun dispatchEvent(reduce: () -> Unit) {
        val receivedNs = System.nanoTime()
        serially {
            eventNs = receivedNs
            reduce()
        }
    }

    private fun handle(event: CallEvent?) {
        if (event is CallEvent.Tick) live?.checkProgress()
        if (event == null) return
        // A finish can both settle a request and end the pause holding its warning.
        // Keep the first write closed until that event's row changes are visible.
        val cues = voice.cues
        if (event is CallEvent.Run && event.event is RunEvent.TurnCompleted) {
            cues.deliveryWindow(open = false, handledStart = false)
        }
        val actions = engine.handleWithLive(event, live, phoneHeld)
        val open = engine.deliveryWindowOpen
        if (!open) cues.deliveryWindow(false, event is CallEvent.SpeechStarted)
        for (action in actions) perform(action)
        if (open) cues.deliveryWindow(true, event is CallEvent.SpeechStarted)
    }

    private fun perform(action: CallAction) {
        when (action) {
            CallAction.OpenGate -> {
                _state.update { it.copy(problem = null) }
                gateWanted = true
                when {
                    // Hands-free calls open the gate as they start, before the voice is ready.
                    settings.handsFree && !voiceReady -> Unit
                    settings.handsFree -> openVoiceGate()
                    // The front couldn't open (no mic, still flushing, not ready): shut the window again.
                    !openVoiceGate() -> post { CallEvent.TalkReleased(now()) }
                }
            }
            CallAction.CloseGate -> {
                gateWanted = false
                voice.closeGate()
            }
            is CallAction.SendVoiceTurn -> sendVoiceTurn(action)
            is CallAction.ScheduleTick -> scope.launch {
                val wait = action.at - now()
                if (wait > 0) waitForTick(wait)
                postTick()
            }
            is CallAction.Speak -> voice.speak(
                action.utteranceId, action.text, action.voice,
                cutIfDucked = action.cutIfDucked, verifiedResult = action.verifiedResult, beginPlayback = { beginPlayback(action) },
            )
            is CallAction.AskJudge -> scope.launch {
                val answer = try {
                    judge.answer(action.question)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // No answer at all: the engine's own time limit hands the turn to the phone's rules.
                    Log.w(TAG, "judge: no answer (${e::class.simpleName})")
                    null
                }
                if (answer != null) post { CallEvent.JudgeAnswered(now(), action.questionId, answer) }
            }
            is CallAction.SwitchBot -> {
                trackDirect(null)
                feedbackWords.invalidate()
                Log.i(TAG, "the call moves to ${action.bot.id}")
                _state.update { it.copy(botId = action.bot.id, botName = action.bot.name) }
                if (!dryRun) follow(action.bot.id)
                if (live != null) tellLiveVoiceOfSwitch(action.bot)
            }
            is CallAction.StopPlayback -> {
                voice.stopPlayback()
                if (action.liveTurnId != null) live?.stop(action.liveTurnId) else stopLivePlayback?.invoke()
            }
            // T-217: speech over a reply turns it down until the judge says what it was. Numbers only in the log.
            CallAction.DuckPlayback -> {
                voice.duck()
                Log.i(TIMING, "barge-in duck afterSpeechMs=${now() - speechStartedAt}")
            }
            CallAction.ResumePlayback -> {
                voice.unduck()
                Log.i(TAG, "barge-in: the reply plays on")
            }
            is CallAction.SwitchMode -> {
                feedbackWords.invalidate()
                Log.i(TAG, "the call is in ${action.mode.name.lowercase()} mode")
                _state.update { it.copy(mode = action.mode) }
                if (action.mode == CallMode.Direct) closeLive()
            }
            is CallAction.SendToLiveVoice -> {
                val at = now()
                Log.i(TIMING, "turn-end atMs=$at chars=${action.text.length} live=true")
                voice.turnEnded(at, action.text)
                // No session (it never opened): as good as refused, so the engine moves to direct mode.
                if (live == null) post { CallEvent.LiveVoice(now(), LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                else sendLive { it.say(action.text, action.note, action.clientTurnId, action.route) }
            }
            is CallAction.KeepLiveExchange -> if (!dryRun) liveExchanges.enqueue(action)
            is CallAction.StartHandOff -> startHandOff(action)
            // A hand-off's progress or result (T-226). Words only, never logged.
            is CallAction.PassContextToLiveVoice -> sendLive { session ->
                session.context(action.text, action.spoken, action.relayTurnId, action.pendingResult)
            }
            is CallAction.PlayCue -> playCue(action, eventNs)
            CallAction.StopCues -> voice.cues.stop()
            is CallAction.CheckBeforeRepeating -> {
                if (action.clientTurnId !in _state.value.directNotices)
                    showDirectNotice(action.clientTurnId, DirectNotice.Unconfirmed)
            }
            is CallAction.LateDirectReply -> {
                val id = action.clientTurnId
                val prior = _state.value.directNotices[id]
                if (prior == DirectNotice.Unconfirmed || prior == DirectNotice.ReceiptMissing) {
                    showDirectNotice(id, DirectNotice.LateReply)
                    if (directTurn == id) trackDirect(null)
                }
            }
            is CallAction.NoAnswer -> {
                val id = action.clientTurnId
                waitingDirect.remove(id)
                // A run can fail after an effect. Silence never resolves a missing receipt,
                // and the HTTP result may still arrive after this event.
                if (id !in _state.value.directNotices) showDirectNotice(id, DirectNotice.NoAnswer)
                Log.i(TAG, "no answer from ${action.bot.id} for ${action.clientTurnId}")
            }
            is CallAction.AppendTranscript -> {
                val answered = action.line.turnId?.takeIf { action.line.speaker is Speaker.Bot }
                if (answered != null && answered == directTurn) trackDirect(null)
                updateDelivery {
                    it.copy(lines = it.lines + action.line,
                        directNotices = if (answered == null) it.directNotices else it.directNotices - answered)
                }
            }
            // T-298: the judge heard a turn already sent as meant for the room. Its line leaves the screen, and the
            // engine never speaks its reply; its run is stopped (StopBotTurn, below). Ids only in the log.
            is CallAction.TakeBackTurn -> {
                waitingDirect.remove(action.clientTurnId)
                if (action.clientTurnId == directTurn) trackDirect(null)
                Log.i(TAG, takeBackLog(action))
                updateDelivery { takenBack(it, action) }
            }
            // T-301's route stops only that turn. Asked once: a 404, 503 or 501 is logged, never retried.
            // What the stop did goes back to the engine: a correction says so, and waits on it (T-313).
            is CallAction.StopBotTurn -> if (!dryRun) stopOutlivingTheCall(sends, backend, action, { Log.i(TAG, it) }) { outcome ->
                post { CallEvent.TurnStopped(now(), action.bot.id, action.turnId, outcome) }
            }
            is CallAction.MarkFeltOff -> {
                Log.i(TAG, "Feel mark at ${action.mark.at} ms")
                if (sendsFeedback && feedback != null) {
                    val marker = feel.marker(action.mark, playbackPlace(context))
                    feedbackWords.marked(marker, action.mark.saidAt, action.mark.verified)
                    receiptJob?.cancel()
                    _state.update { it.copy(feedbackMarkId = marker.recordId, feedbackStatus = null) }
                    feedback.send(marker, feedbackPairing)
                    receiptJob = scope.launch(serial) {
                        feedback.statuses.collect { statuses ->
                            val status = feedbackSummary(statuses.filter { it.recordId == marker.recordId })
                            if (status != null) _state.update { it.receiptFor(marker.recordId, status) }
                        }
                    }
                }
            }
            is CallAction.IncludeFeedbackWords -> if (sendsFeedback && feedback != null) {
                // A repeated command must not turn a confirmed or uncertain upload into a refusal.
                if (feedbackWords.requested) return
                val connected = { feedbackConnection.permits(action.requestedAt) }
                val checked = if (connected()) action else action.copy(allowed = false)
                val words = feedbackWords.request(checked, now(), _state.value.botId, _state.value.lines) {
                    live?.currentWords()?.let { TranscriptLine(it.readyAt, Speaker.Radio, it.text, it.turnId) }
                }
                receiptJob?.cancel()
                val message = if (words == null) FeedbackWords.UNAVAILABLE else "Checking whether words can be attached…"
                feedback.wordsStatus(_state.value.feedbackMarkId, message)
                _state.update { it.copy(feedbackStatus = message) }
                if (words != null) sends.launch {
                    val result = feedback.attach(words, feedbackPairing, connected)
                    feedback.wordsStatus(words.recordId, result)
                    _state.update { it.receiptFor(words.recordId, result) }
                }
            }
            is CallAction.RecordTiming -> action.timing.let {
                // Numbers only: what was said is never logged.
                Log.i(TIMING, "turn-timing endOfTurnMs=${it.endOfTurnMs} judgeWaitMs=${it.sentAt - it.turnEndedAt} firstAudioMs=${it.firstAudioMs} outcome=${it.outcome} " +
                    "waitFrom=${it.waitFrom} cues=${it.cues.size} stalls=${it.stalls?.count} stallMs=${it.stalls?.ms} playbackEnd=${it.playbackEnd}")
                feel.timing(it, playbackPlace(context))
            }
            is CallAction.EndCall -> {
                val noun = if (waitingDirect.isEmpty()) "queued job" else "request"
                val count = action.unsentHandOffs + waitingDirect.size + synchronized(waitingForStream) {
                    waitingForStream.size.also { waitingForStream.clear() }
                }
                waitingDirect.clear()
                if (count > 0) context.mainExecutor.execute {
                    val unsent = if (count == 1) "1 $noun was" else "$count ${noun}s were"
                    Toast.makeText(context, "Call ended. $unsent not sent.", Toast.LENGTH_LONG).show()
                }
                finish()
            }
            // A card's spoken answer, and the lock check at that moment (T-218; tested through CardAnswers, T-345).
            is CallAction.AnswerApproval, is CallAction.AnswerQuestion -> cardAnswers.handle(action)
            // Not emitted by any rule yet (see CallAction).
            else -> Log.w(TAG, unhandled(action))
        }
    }

    /** End the live session (the call moved to direct mode, or ended). Serial queue only. */
    private fun closeLive() {
        stopLivePlayback = null
        pendingSwitch = null
        live?.close()
        live = null
        _state.update { it.copy(liveName = null) }
    }

    /**
     * The engine passes a job on (T-226; ADR 0002): today to a bot, as a voice turn whose run reports back under
     * [CallAction.StartHandOff.clientTurnId]. The live turn it came from already logged its timing.
     */
    private fun startHandOff(action: CallAction.StartHandOff) {
        val bot = action.bot
        Log.i(TAG, "hand-off to ${bot.id} chars=${action.text.length}")
        if (dryRun) {
            Log.i(TAG, "dry run: not handing off to ${bot.id}")
            return
        }
        val stream = follow(bot.id)
        val id = action.clientTurnId
        synchronized(waitingForStream) { waitingForStream[id] = bot }
        sends.launch {
            val run = stream.sendHandOff(action) {
                synchronized(waitingForStream) { waitingForStream.remove(id) != null }
            }
            if (run != null) post {
                // A subscription timeout never reached the POST.
                synchronized(waitingForStream) { waitingForStream.remove(id) }
                CallEvent.Run(now(), run)
            }
        }
    }

    /** A new hold invalidates a recorder being built, even if it ends before setup finishes. */
    private fun openVoiceGate(): Boolean {
        val permit = capture
        if (permit.held || ended || endWanted) return false
        return voice.openGate(permit)
    }

    private fun trackDirect(client: String?) {
        directTurn = client
        val previous = directProblem ?: return
        directProblem = null
        _state.update { if (it.problem == previous) it.copy(problem = null) else it }
    }

    private fun sendVoiceTurn(action: CallAction.SendVoiceTurn) {
        val at = now()
        // The end of the turn, for the Feel page's timings (T-214) and T-213's proof.
        Log.i(TIMING, "turn-end atMs=$at chars=${action.text.length}")
        voice.turnEnded(at, action.text)
        // shortcut: no test drives this return; it is read, not run (PR #50). A dry run's turn reaches no bot only
        // because of it. Upgrade to a test that sends a turn through a dry-run call when a CallRuntime harness exists.
        // A dry run still asks the judge (AskJudge above), which sends the heard text when the judge chain is on.
        if (dryRun) {
            Log.i(TAG, "dry run: not sending the turn to ${action.bot.id}")
            proofReply?.let { reply ->
                scope.launch {
                    delay(PROOF_REPLY_DELAY_MS)
                    for (run in proofReplyEvents(action.bot.id, action.clientTurnId, reply)) post { CallEvent.Run(now(), run) }
                }
            }
            return
        }
        trackDirect(action.clientTurnId)
        action.transferredLine?.let { original ->
            // Two requests can have identical words. Relabel only the exact line appended in Live.
            _state.update { state ->
                state.copy(lines = state.lines.map { line ->
                    if (line === original) line.copy(directRequestId = action.clientTurnId) else line
                })
            }
        }
        // Saved changes already have their own subscription-bound admission. For ordinary
        // turns an established stream permits immediate dispatch, even when settling End.
        val stream = follow(action.bot.id)
        if (action.correction != null || stream.readyForDirect) {
            sendAdmittedDirect(action)
            return
        }
        val deadline = at + BotStreamFollower.BASELINE_WAIT_MS
        waitingDirect[action.clientTurnId] = action
        scope.launch(serial) {
            val ready = stream.awaitDirect(deadline, ::now)
            if (waitingDirect.remove(action.clientTurnId) == null) return@launch
            if (ready) sendAdmittedDirect(action)
            else reportDirectProblem(action, "Not sent: couldn't connect to ${action.bot.name}.", refused = true)
        }
    }

    // The player checks this row under the same lock just before its first write.
    // A refusal, answer or take-back that wins the lock cancels only that request's warning.
    private fun updateDelivery(change: (CallUiState) -> CallUiState) {
        synchronized(voice.cues) { _state.update(change) }
    }

    private fun showDirectNotice(client: String, notice: DirectNotice) {
        if (dryRun) return
        updateDelivery { state ->
            // A reply or take-back can beat the HTTP response. Match only the original row.
            if (state.lines.none { it.directRequestId == client } ||
                state.lines.any { it.speaker is Speaker.Bot && it.turnId == client }) state
            else state.copy(directNotices = state.directNotices + (client to notice))
        }
    }

    private fun reportDirectProblem(action: CallAction.SendVoiceTurn, message: String, refused: Boolean) = post {
        val id = action.clientTurnId
        val prior = _state.value.directNotices[id]
        if (prior == null || prior == DirectNotice.NoAnswer || prior == DirectNotice.Unconfirmed) {
            showDirectNotice(id, if (refused) DirectNotice.NotSent else DirectNotice.ReceiptMissing)
            if (directTurn == id) {
                val previous = directProblem
                directProblem = message
                _state.update { if (it.problem == null || it.problem == previous) it.copy(problem = message) else it }
            }
        }
        // A lost receipt cannot close a possibly running turn. The stream can still
        // answer it, and the engine's normal start and silence limits bound the wait.
        if (refused) CallEvent.Run(now(), RunEvent.TurnCompleted(action.bot.id, null, action.clientTurnId, "failure"))
        else null
    }

    private fun sendAdmittedDirect(action: CallAction.SendVoiceTurn) {
        sends.launch {
            try {
                if (!sendDirect(backend, action)) {
                    reportDirectProblem(action, "Change not sent. Check the original job and ask again.", refused = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refused = sendRefused(e)
                val message = when {
                    refused -> "Not sent: ${e.message}"
                    action.correction != null -> "I couldn't confirm the change. Check the job before asking again."
                    else -> DirectNotice.ReceiptMissing.label
                }
                reportDirectProblem(action, message, refused)
            }
        }
    }

    /** The screen's phase, from what the engine and the adapters report. Serial queue only. */
    private fun refresh() {
        val status = engine.status
        val phase = when {
            ended -> CallPhase.Ended
            !voiceReady -> preparing
            !streamOpen -> CallPhase.Connecting
            else -> phaseOf(status)
        }
        _state.update { it.copy(phase = phase, gateOpen = engine.micOpen && !ended, unansweredName = status.unanswered?.name) }
    }

    /**
     * The bots the call can move to, each with its voice for this call's engine, from the backend's
     * bot list (T-215). Without it the call stays with its bot: the engine moves only to a bot it knows.
     */
    private suspend fun learnRoster() {
        val bots = try {
            withTimeoutOrNull(ROSTER_TIMEOUT_MS) { backend.listBots() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "no bot list for switching bots: ${e.message}")
            null
        } ?: return
        // Keep the voice chosen for this call, but never replace a fresh name with a
        // cached one. That could make two bots with the same name look distinct.
        val roster = bots.map { CallBot(it.id, it.name, if (it.id == bot.id) bot.voice else voiceEngine.voiceFor(it)) }
        post {
            // Publish the list only after a reconnect can no longer admit these jobs.
            waitingDirect.values.removeAll { action ->
                val missing = !AddressingRules.uniqueRecipient(action.bot, roster)
                if (missing) reportDirectProblem(action, "Not sent: couldn't identify one bot.", refused = true)
                missing
            }
            val unsent = synchronized(waitingForStream) {
                val missing = waitingForStream.filterValues { !AddressingRules.uniqueRecipient(it, roster) }.keys
                waitingForStream.keys.removeAll(missing)
                missing
            }
            val names = roster.associate { it.id to it.name }
            _state.update { state -> state.copy(botName = names[state.botId] ?: state.botName, botNames = names) }
            CallEvent.Roster(now(), roster, unsent)
        }
    }

    /** Follow [botId]'s stream from now until the call ends, once per bot. Serial queue only. */
    private fun follow(botId: String): BotStreamFollower = followed.getOrPut(botId) {
        BotStreamFollower(
            backend, botId,
            isDone = { !scope.isActive || ended },
            onOpened = { serially { streamOpen = true } },
            onEvent = { event -> event.toRunEvent()?.let { run -> handle(CallEvent.Run(now(), run)) } },
            dispatch = ::dispatchEvent,
            onUnauthorized = { message -> _state.update { it.copy(problem = message) } },
            log = { Log.w(TAG, it) },
        ).also { stream -> scope.launch { stream.run() } }
    }

    /** What the after-call tap is about, once the call has ended; null if it ended before it was ready to talk,
     *  or its bot's stream never opened and no turn was sent. */
    @Volatile var endedCall: EndedCall? = null
        private set

    private fun finish() {
        if (ended) return
        ended = true
        feedbackConnection.stop()
        val last = _state.value
        if (sendsFeedback) feel.timings(last.botId, settings, now())?.let { feedback?.send(it, feedbackPairing) }
        if (voiceReady && sendsFeedback) endedCall = feel.ended(last.botId, last.botName, settings, now(), streamOpen)
            ?.copy(feedbackPairing = feedbackPairing)
        refresh()
        closeLive()
        voice.close()
        scope.cancel()
        onEnded()
    }

    companion object {
        private const val TAG = "RadioCall"
        private val LIVE_READS = setOf("current_time", "weather", "calendar", "todays_plan")
        private const val TIMING = "RadioTurnTiming"
        private const val TICK_MS = 1_000L
        private const val ROSTER_TIMEOUT_MS = 10_000L

        /** Why the backend had no live voice, as the engine hears it: each means direct mode. */
        fun liveRefusal(reason: LiveUnavailableReason): LiveRefusal = when (reason) {
            LiveUnavailableReason.Credit -> LiveRefusal.Credit
            LiveUnavailableReason.Quota -> LiveRefusal.Quota
            LiveUnavailableReason.Key -> LiveRefusal.Key
            LiveUnavailableReason.Off, LiveUnavailableReason.Network -> LiveRefusal.Network
        }

        /** The lines of a live exchange that Radio keeps: Burooj's and the live voice's. */
        fun liveLines(lines: List<TranscriptLine>): List<LiveLine> = lines.mapNotNull { line ->
            when (line.speaker) {
                Speaker.Burooj -> LiveLine(LiveSpeaker.Burooj, line.text)
                Speaker.Radio -> LiveLine(LiveSpeaker.LiveVoice, line.text)
                is Speaker.Bot -> null
            }
        }

        /** What a call starts with: [base] and the cues switch as it stands in [radio] (off, on a fresh install). */
        fun startingSettings(base: CallSettings, radio: RadioSettings): CallSettings = base.copy(cues = radio.cuesEnabled.value)

        /** The settings after the cues switch becomes [on], or null if it already is: nothing to tell the engine. */
        fun settingsWithCues(current: CallSettings, on: Boolean): CallSettings? =
            if (current.cues == on) null else current.copy(cues = on)

        /**
         * What the end of a phone call that held the call tells the engine (T-273): hands-free, the
         * talk control's press, so the microphone comes back as the interruption had shut it. Not if
         * the microphone is somehow still open, where a press would send the turn; push-to-talk waits
         * for Burooj's own press.
         */
        fun afterHold(handsFree: Boolean, micOpen: Boolean, at: Long): CallEvent? =
            if (handsFree && !micOpen) CallEvent.TalkPressed(at) else null

        /**
         * What an interruption (a phone call, another app's audio, a dead microphone) tells the
         * engine: the talk control's release, to shut the gate; what was heard so far still goes as
         * the turn. Push-to-talk only while talking. Hands-free the gate stays open while a reply
         * is awaited or plays, so always, and the engine ignores it if the gate is already shut.
         */
        fun interruption(handsFree: Boolean, status: CallStatus, at: Long): CallEvent? =
            if (handsFree || status.talking) CallEvent.TalkReleased(at) else null

        /**
         * The event that starts the engine's call. [startedLocked] has no default here, unlike the event's own (locked):
         * without it the engine takes every call as locked, and no answer is ever spoken (T-218, pinned by T-345).
         */
        fun callStarted(at: Long, bot: CallBot, mode: CallMode, settings: CallSettings, ownVoice: Boolean, startedLocked: Boolean) =
            CallEvent.CallStarted(at, bot, mode, settings, ownVoice = ownVoice, startedLocked = startedLocked,
                protectDirect = ownVoice && settings.handsFree)

        /**
         * A locked start rules out all spoken card answers. A later lock or dark screen ([lockedNow]) still
         * allows an approval denial (T-345 item 3). Denial closes the card, even if the word was unintended.
         */
        fun mayAnswerByVoice(startedLocked: Boolean, lockedNow: Boolean, denies: Boolean = false): Boolean =
            !startedLocked && (denies || !lockedNow)

        /**
         * The choice a spoken answer gives an approval (T-218): once or deny, never session or always, which would
         * change what the bot may do from then on. None at all from a call that started on a locked phone.
         */
        fun approvalChoice(approved: Boolean, startedLocked: Boolean): String? = when {
            startedLocked -> null
            approved -> SpokenApprovals.ONCE
            else -> SpokenApprovals.DENY
        }

        /** What to log for an action no adapter handles yet: its kind, never its text (a hand-off or a
         *  question carries what Burooj said). */
        fun unhandled(action: CallAction): String = "no adapter for ${action::class.simpleName} yet"

        /** How long a proof call's bot takes to answer (T-217's barge-in proofs). */
        const val PROOF_REPLY_DELAY_MS = 1_000L

        internal suspend fun sendDirect(backend: Backend, action: CallAction.SendVoiceTurn): Boolean {
            val permit = action.correction
            val receipt = if (permit != null) {
                backend.sendCorrection(action.bot.id, action.text, action.clientTurnId, permit::awaitAdmission) ?: return false
            } else backend.sendVoiceTurn(action.bot.id, action.text, action.clientTurnId)
            if (receipt.botId != action.bot.id || receipt.clientMessageId != action.clientTurnId)
                throw BackendException.BadAnswer(IllegalArgumentException("Mismatched call receipt"))
            return true
        }

        private fun sendRefused(e: Exception) = when (e) {
            is BackendException.Http -> e.status in 400..499 && e.status != 408
            is BackendException -> !e.retryable || e is BackendException.NotRouted
            else -> false
        }

        /** One attempt. A lost response says nothing about what the bot did. Only a definite refusal ends
         *  the hand-off here. Even a 503 not_accepted can follow an applied redirect (T-382). */
        internal suspend fun sendHandOff(
            backend: Backend,
            action: CallAction.StartHandOff,
            log: (String) -> Unit,
        ): RunEvent? = try {
            val receipt = backend.sendHandOff(action.bot.id, action.text, action.clientTurnId)
            if (receipt.botId == action.bot.id && receipt.clientMessageId == action.clientTurnId)
                RunEvent.HandOffAccepted(receipt.botId, receipt.clientMessageId)
            else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val refused = sendRefused(e)
            log("hand-off ${if (refused) "refused" else "unconfirmed"} (${e::class.simpleName})")
            if (refused) RunEvent.TurnCompleted(action.bot.id, null, action.clientTurnId, "failure") else null
        }

        /** A proof call's bot answering [clientTurnId] with [reply], as the backend's stream would: no bot run. */
        fun proofReplyEvents(botId: String, clientTurnId: String, reply: String): List<RunEvent> {
            val turnId = "proof-$clientTurnId"
            return listOf(
                RunEvent.TurnStarted(botId, turnId, clientTurnId),
                RunEvent.BotMessage(botId, turnId, "$turnId-message", reply, complete = true),
                RunEvent.TurnCompleted(botId, turnId, clientTurnId, "success"),
            )
        }

        /** The screen once [action]'s line is taken back (T-298): that line leaves it; every other stays, one said in
         *  the same words at another time too. */
        fun takenBack(state: CallUiState, action: CallAction.TakeBackTurn): CallUiState =
            state.copy(lines = state.lines - action.line, directNotices = state.directNotices - action.clientTurnId)

        /**
         * Send [action]'s stop on [sends], the scope that outlives the call: the take-back and the end can come in one
         * batch ("Otto, bye" said within the room line's verdict), and the call's own scope is cancelled at the end
         * before a stop launched on it leaves the phone (PR #34 round 5, Opus N1).
         */
        fun stopOutlivingTheCall(
            sends: CoroutineScope, backend: Backend, action: CallAction.StopBotTurn, log: (String) -> Unit,
            answered: (TurnStopOutcome) -> Unit = {},
        ): Job = sends.launch {
            val (outcome, line) = stopRun(backend, action)
            log(line)
            answered(outcome)
        }

        suspend fun stopTakenBack(backend: Backend, action: CallAction.StopBotTurn): String = stopRun(backend, action).second

        /** Stop [action]'s run, once: what it did, for the engine (T-313; anything but the route's two answers is
         *  [TurnStopOutcome.Unknown]), and the log's line. */
        suspend fun stopRun(backend: Backend, action: CallAction.StopBotTurn): Pair<TurnStopOutcome, String> {
            val which = "taken back: run ${action.turnId} of ${action.bot.id}"
            return try {
                when (backend.stopTurn(action.bot.id, action.turnId)) {
                    TurnStop.Stopping -> TurnStopOutcome.Stopping to "$which stopping"
                    TurnStop.AlreadyFinished -> TurnStopOutcome.AlreadyFinished to "$which already finished"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException.Http) {
                TurnStopOutcome.Unknown to "$which not stopped (${e.status})"
            } catch (e: Exception) {
                TurnStopOutcome.Unknown to "$which not stopped (${e::class.simpleName})"
            }
        }

        /** What the log says of a take-back: ids only, never the line. */
        fun takeBackLog(action: CallAction.TakeBackTurn): String =
            "taken back: ${action.clientTurnId} to ${action.bot.id}, meant for the room"

        /** The screen's phase for the engine's [status], once the voice and the stream are up. */
        fun phaseOf(status: CallStatus): CallPhase = when {
            status.talking -> CallPhase.Listening
            status.recognising -> CallPhase.Recognising
            status.speaking -> CallPhase.Speaking
            status.asking -> CallPhase.Waiting
            status.unanswered != null -> CallPhase.NoAnswer
            status.gateClosed -> CallPhase.GateClosed
            else -> CallPhase.Ready
        }
    }
}

/** Close the session's queue before a playback stop can advance it, and before opening the microphone. */
internal fun CallEngine.handleWithLive(event: CallEvent, live: LiveSession?, phoneHeld: Boolean = false): List<CallAction> =
    handle(event).also {
        live?.allowPlayback(livePlaybackAllowed, interrupt = event is CallEvent.TalkPressed)
        if (event is CallEvent.PhoneHold) live?.phoneHold(event.held || phoneHeld)
    }
