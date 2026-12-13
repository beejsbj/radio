package dev.burooj.cockpitradio.calling

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.CallStatus
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.Keyword
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.voice.AudioInput
import dev.burooj.cockpitradio.voice.SpeechTuning
import dev.burooj.cockpitradio.voice.SpokenTiming
import dev.burooj.cockpitradio.voice.TurnModel
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.voice.VoiceFront
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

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
)

sealed interface CallPhase {
    /** Getting the speech models ready; [percent] of the download. It carries on if the call ends. */
    data class Preparing(val percent: Int) : CallPhase
    /** The models must download on a metered network: about [megabytes] MB. Waits for a tap. */
    data class NeedsDownloadConsent(val megabytes: Long, val mobile: Boolean) : CallPhase
    /** The voice is ready but the bot's stream hasn't opened yet. */
    data object Connecting : CallPhase
    data object Ready : CallPhase
    data object Listening : CallPhase
    data object Recognising : CallPhase
    data object Waiting : CallPhase
    data object Speaking : CallPhase
    /** The bot didn't answer the last turn (CallAction.NoAnswer); Burooj can ask again. */
    data object NoAnswer : CallPhase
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
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallRuntime(
    context: Context,
    private val backend: Backend,
    private val bot: CallBot,
    private val onEnded: () -> Unit,
    private val voiceEngine: VoiceEngine = VoiceEngine.Default,
    private val settings: CallSettings = CallSettings(handsFree = true),
    input: ((clock: () -> Long, endCall: () -> Unit) -> AudioInput)? = null,
    private val dryRun: Boolean = false,
    private val judge: Judge = callJudge(backend) { Log.i(TAG, it) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Sends Burooj's turns. Ending the call does not cancel it, so a turn sent as the call ends
     *  (the engine sends held turns on End call) still reaches its bot; the backend's own
     *  timeouts bound it. */
    private val sends = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val startedAt = SystemClock.elapsedRealtime()
    private fun now(): Long = SystemClock.elapsedRealtime() - startedAt

    private val engine = CallEngine("c_" + UUID.randomUUID().toString().replace("-", "").take(12))

    private val _state = MutableStateFlow(CallUiState(bot.id, bot.name, handsFree = settings.handsFree))
    val state: StateFlow<CallUiState> = _state.asStateFlow()

    // Touched only on the serial queue.
    private var ended = false
    private var voiceReady = false
    private var streamOpen = false
    private var preparing: CallPhase = CallPhase.Preparing(0)
    private var downloadConsent: CompletableDeferred<Boolean>? = null
    // Hands-free: the engine opened the gate before the voice was ready; open it once it is.
    private var gateWanted = false
    // The bots whose streams this call follows: its own, and each one it has moved to.
    private val followed = mutableSetOf<String>()

    private val audioInput: AudioInput? = input?.invoke(::now) { end() }

    private val voice = VoiceFront(context.applicationContext, scope, ::now, object : VoiceFront.Listener {
        override fun onModelsProgress(percent: Int) = serially { preparing = CallPhase.Preparing(percent) }

        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean): Boolean {
            val answer = CompletableDeferred<Boolean>()
            serially {
                downloadConsent = answer
                preparing = CallPhase.NeedsDownloadConsent((bytes + 999_999) / 1_000_000, mobile)
            }
            return answer.await().also { serially { preparing = CallPhase.Preparing(0) } }
        }

        override fun onReady() = serially {
            voiceReady = true
            if (gateWanted) openVoiceGate()
        }
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) =
            post { CallEvent.SpeechSegment(now(), startedAt, endedAt, transcript) }
        override fun onEndOfTurn() = post { CallEvent.EndOfTurn(now()) }
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {
            val playback = when {
                started -> PlaybackState.Started
                finished -> PlaybackState.Finished
                else -> PlaybackState.Stopped
            }
            post { CallEvent.Playback(now(), utteranceId, playback) }
        }
        override fun onInterrupted(reason: String) {
            _state.update { it.copy(problem = reason) }
            post { interruption(settings.handsFree, engine.status, now()) }
        }
        override fun onProblem(message: String) = _state.update { it.copy(problem = message) }
        override fun onSpeechStarted(at: Long) = post { CallEvent.SpeechStarted(at) }
        override fun onTurnModel(pausedAt: Long, probability: Float) = post {
            CallEvent.TurnModelVerdict(now(), pausedAt, complete = probability >= TurnModel.THRESHOLD, probability = probability)
        }
        override fun onKeyword(at: Long, keyword: Keyword) = post { CallEvent.KeywordHit(at, keyword) }
    }, engine = voiceEngine, handsFree = settings.handsFree, input = audioInput)

    fun start() {
        post { CallEvent.CallStarted(now(), bot, CallMode.Direct, settings) }
        scope.launch { voice.prepare() }
        scope.launch { learnRoster() }
        if (!dryRun) serially { follow(bot.id) }
        scope.launch {
            // Timed rules (no answer, a lost end of turn) need time to pass in the engine.
            while (isActive) {
                delay(TICK_MS)
                post { CallEvent.Tick(now()) }
            }
        }
    }

    /**
     * The talk control, decided on the queue. Push-to-talk: off if it is on, on if it is off, from
     * the engine. Hands-free: send the turn now, or, if the microphone isn't running (permission
     * came after the call started), start it again. After an interruption the engine has shut
     * the gate, and the press opens it again.
     */
    fun talk() = post {
        when {
            !settings.handsFree -> if (engine.status.talking) CallEvent.TalkReleased(now()) else CallEvent.TalkPressed(now())
            voiceReady && gateWanted && !voice.isListening -> null.also { openVoiceGate() }
            else -> CallEvent.TalkPressed(now())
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

    /** Burooj agreed to download the models on a metered network. */
    fun allowDownload() = serially { downloadConsent?.complete(true) }

    fun end() = post { CallEvent.EndRequested(now()) }

    /** Run [block] on the serial queue, then refresh the screen from the engine. */
    private fun serially(block: () -> Unit) {
        scope.launch(serial) {
            block()
            refresh()
        }
    }

    /** Feed the engine the event [make] returns (none for null), on the serial queue. */
    private fun post(make: () -> CallEvent?) = serially {
        val event = make()
        if (event != null) for (action in engine.handle(event)) perform(action)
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
                    !voice.openGate() -> post { CallEvent.TalkReleased(now()) }
                }
            }
            CallAction.CloseGate -> {
                gateWanted = false
                voice.closeGate()
            }
            is CallAction.SendVoiceTurn -> sendVoiceTurn(action)
            is CallAction.ScheduleTick -> scope.launch {
                val wait = action.at - now()
                if (wait > 0) delay(wait)
                post { CallEvent.Tick(now()) }
            }
            is CallAction.Speak -> voice.speak(action.utteranceId, action.text, action.voice)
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
                Log.i(TAG, "the call moves to ${action.bot.id}")
                _state.update { it.copy(botId = action.bot.id, botName = action.bot.name) }
                if (!dryRun) follow(action.bot.id)
            }
            CallAction.StopPlayback -> voice.stopPlayback()
            is CallAction.NoAnswer -> Log.i(TAG, "no answer from ${action.bot.id} for ${action.clientTurnId}")
            is CallAction.AppendTranscript -> _state.update { it.copy(lines = it.lines + action.line) }
            is CallAction.EndCall -> finish()
            // Not emitted by any rule yet (see CallAction).
            else -> Log.w(TAG, "no adapter for $action yet")
        }
    }

    /** Hands-free: start the microphone. If it can't (no permission yet), the talk control retries. */
    private fun openVoiceGate() {
        if (!voice.openGate()) Log.w(TAG, "hands-free: the microphone didn't start")
    }

    private fun sendVoiceTurn(action: CallAction.SendVoiceTurn) {
        val at = now()
        // The end of the turn, for the Feel page's timings (T-214) and T-213's proof.
        Log.i(TIMING, "turn-end atMs=$at chars=${action.text.length}")
        voice.turnEnded(at, action.text)
        if (dryRun) {
            Log.i(TAG, "dry run: not sending the turn to ${action.bot.id}")
            return
        }
        sends.launch {
            try {
                backend.sendVoiceTurn(action.bot.id, action.text, action.clientTurnId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(problem = "Not sent: ${e.message}") }
                // The turn ends here as a failure, so the engine says no answer and moves on.
                post { CallEvent.Run(now(), RunEvent.TurnCompleted(action.bot.id, null, action.clientTurnId, "failure")) }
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
        _state.update { it.copy(phase = phase, gateOpen = status.talking && !ended) }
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
        val roster = bots.map { if (it.id == bot.id) bot else CallBot(it.id, it.name, voiceEngine.voiceFor(it)) }
        _state.update { state -> state.copy(botNames = roster.associate { it.id to it.name }) }
        post { CallEvent.Roster(now(), roster) }
    }

    /** Follow [botId]'s stream from now until the call ends, once per bot. Serial queue only. */
    private fun follow(botId: String) {
        if (followed.add(botId)) scope.launch { followBot(botId) }
    }

    /** Follow a bot's live stream for the length of the call, reconnecting where it left off. */
    private suspend fun followBot(botId: String) {
        var after: StreamCursor? = null
        var epoch: String? = null
        var backoffMs = 1_000L
        while (scope.isActive && !ended) {
            try {
                backend.events(botId, after).collect { event ->
                    backoffMs = 1_000L
                    if (event is ConversationEvent.StreamOpened) {
                        epoch = event.epoch
                        serially { streamOpen = true }
                    } else {
                        after = StreamCursor(epoch, event.seq)
                    }
                    event.toRunEvent()?.let { run -> post { CallEvent.Run(now(), run) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException.Unauthorized) {
                _state.update { it.copy(problem = e.message) }
                return
            } catch (e: Exception) {
                Log.w(TAG, "bot stream dropped: ${e.message}")
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
        }
    }

    private fun finish() {
        if (ended) return
        ended = true
        refresh()
        voice.close()
        scope.cancel()
        onEnded()
    }

    companion object {
        private const val TAG = "RadioCall"
        private const val TIMING = "RadioTurnTiming"
        private const val TICK_MS = 1_000L
        private const val ROSTER_TIMEOUT_MS = 10_000L

        /**
         * What an interruption (a phone call, another app's audio, a dead microphone) tells the
         * engine: the talk control's release, to shut the gate; what was heard so far still goes as
         * the turn. Push-to-talk only while talking. Hands-free the gate stays open while a reply
         * is awaited or plays, so always, and the engine ignores it if the gate is already shut.
         */
        fun interruption(handsFree: Boolean, status: CallStatus, at: Long): CallEvent? =
            if (handsFree || status.talking) CallEvent.TalkReleased(at) else null

        /** The screen's phase for the engine's [status], once the voice and the stream are up. */
        fun phaseOf(status: CallStatus): CallPhase = when {
            status.talking -> CallPhase.Listening
            status.recognising -> CallPhase.Recognising
            status.speaking -> CallPhase.Speaking
            status.asking -> CallPhase.Waiting
            status.unanswered != null -> CallPhase.NoAnswer
            else -> CallPhase.Ready
        }
    }
}
