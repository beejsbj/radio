package dev.burooj.cockpitradio.voice

import android.content.Context
import android.os.SystemClock
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.Keyword
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.call.RecorderStatus
import dev.burooj.cockpitradio.call.VoiceMessageAction
import dev.burooj.cockpitradio.call.VoiceMessageEvent
import dev.burooj.cockpitradio.call.VoiceMessageRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the microphone side reports to the runtime. Times are on the runtime's clock. */
interface MicListener {
    fun onModelsProgress(percent: Int)
    fun onNeedsDownload(bytes: Long, mobile: Boolean)
    fun onSpeechStarted(at: Long)
    fun onSegment(startedAt: Long, endedAt: Long, transcript: String)
    fun onKeyword(at: Long, keyword: Keyword)
    fun onInterrupted()
    fun onProblem(message: String)
}

/** The microphone and recogniser the runtime drives: [VoiceFront] in production, a stand-in in tests. */
interface MessageMic {
    /** Gets the models and loads them. Returns when they are ready, or can't be (the listener says why). */
    suspend fun prepare(): Boolean
    fun open(): Boolean
    fun close()

    /** Frees everything, for good. */
    fun release()
}

/** What the conversation screen shows of the recorder. */
data class MessageUi(
    val status: RecorderStatus = RecorderStatus(),
    /** A plain-words line when something stops it working, or the models are still arriving. */
    val notice: String? = null,
    /** The speech models are loading: the first recording after the screen opens waits for them. */
    val preparing: Boolean = false,
)

/**
 * Records voice messages for the open conversation (T-224): feeds what the screen and the microphone
 * report to [VoiceMessageRecorder], one event at a time, and does what it asks.
 *
 * Privacy, by construction: the microphone's audio never reaches this class (the front turns it into
 * words in memory); the words are held by the recorder only for a recording Burooj started, and leave it
 * as a send or a draft; nothing here logs them or writes them anywhere.
 */
class VoiceMessageRuntime(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val newMic: (MicListener) -> MessageMic,
    /** The words to send to [CallBot] as a voice message. */
    private val onSend: (CallBot, String) -> Unit,
    /** A recording that did not end in a send: the words go to the composer. */
    private val onDraft: (CallBot, String) -> Unit,
) {
    private val recorder = VoiceMessageRecorder()
    /** What the screen and the microphone say, in order, plus [Unload]: both are handled one at a time. */
    private val events = Channel<Any>(Channel.UNLIMITED)

    /** Free the recogniser and microphone for good, in order with the events before it. */
    private object Unload

    /** [Unload] for memory pressure: it only applies if the screen is still not in front when it is handled. */
    private object Trim

    /** Whether the screen is in front: set by [opened], cleared by [paused], read where the models might be dropped. */
    @Volatile private var inFront = false
    private val _ui = MutableStateFlow(MessageUi())
    val ui: StateFlow<MessageUi> = _ui.asStateFlow()

    /** Bumped each time the screen is left, so work begun for an earlier visit can tell it is stale. */
    @Volatile private var generation = 0
    private var mic: MessageMic? = null
    private var micReady = false
    private val ticks = mutableListOf<Job>()
    private val worker: Job = scope.launch {
        for (event in events) when (event) {
            is VoiceMessageEvent -> handle(event)
            Unload -> unload()
            Trim -> if (!inFront) unload()
        }
    }

    // What the screen says ---------------------------------------------------------------------------

    fun opened(bot: CallBot, spokenTrigger: Boolean) {
        inFront = true
        post { VoiceMessageEvent.Opened(it, bot, spokenTrigger) }
    }

    /**
     * The screen is no longer in front but may come back at once (the notification shade, a dialog, split screen): the
     * microphone goes off and a recording in progress is handed back, but the recogniser and its speech models stay
     * loaded, so coming back doesn't reload them (it takes seconds). They stay for as long as the screen is paused (no
     * timeout), until it stops ([closed], from ON_STOP) or the phone is short of memory ([trimmed]).
     */
    fun paused() {
        inFront = false
        // At once, not in the queue: the queue may be waiting on the models in openMic(), which must then not turn the microphone on.
        generation++
        post { VoiceMessageEvent.Closed(it) }
    }

    /** The screen is stopped or gone: everything [paused] does, and the recogniser and microphone are freed for good. */
    fun closed() {
        paused()
        events.trySend(Unload)
    }
    /**
     * The phone is short of memory: a screen that is paused gives the models up (its next visit loads them again); a
     * screen in front keeps them, it is using them.
     */
    fun trimmed() {
        if (!inFront) events.trySend(Trim)
    }
    fun spokenTriggerChanged(enabled: Boolean) = post { VoiceMessageEvent.SpokenTriggerChanged(it, enabled) }
    fun pressed() = post { VoiceMessageEvent.ControlPressed(it) }
    fun released() = post { VoiceMessageEvent.ControlReleased(it) }
    fun cancel() = post { VoiceMessageEvent.CancelRequested(it) }
    fun dismissNotice() = _ui.update { it.copy(notice = null) }

    /** Ends everything, for good: any recording not yet sent is handed back as a draft first. */
    fun close() {
        closed()
        events.close()
    }

    private fun post(make: (Long) -> VoiceMessageEvent) {
        events.trySend(make(clock()))
    }

    // What the microphone says ------------------------------------------------------------------------

    private val listener = object : MicListener {
        override fun onModelsProgress(percent: Int) = _ui.update { it.copy(notice = "Getting the speech models… $percent%") }

        override fun onNeedsDownload(bytes: Long, mobile: Boolean) {
            val mb = (bytes + 999_999) / 1_000_000
            _ui.update {
                it.copy(notice = "Voice messages need the speech models (about $mb MB)." +
                    if (mobile) " Start a call once on Wi-Fi to get them." else " Start a call once to get them.")
            }
        }

        override fun onSpeechStarted(at: Long) = post { VoiceMessageEvent.SpeechStarted(it) }

        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) =
            post { VoiceMessageEvent.SpeechSegment(it, startedAt, endedAt, transcript) }

        override fun onKeyword(at: Long, keyword: Keyword) = post { VoiceMessageEvent.KeywordHit(it, keyword) }

        override fun onInterrupted() = post { VoiceMessageEvent.MicStopped(it) }

        override fun onProblem(message: String) {
            _ui.update { it.copy(notice = message) }
            post { VoiceMessageEvent.MicStopped(it) }
        }
    }

    // One event at a time ------------------------------------------------------------------------------

    private suspend fun handle(event: VoiceMessageEvent) {
        val actions = recorder.handle(event)
        _ui.update { it.copy(status = recorder.status) }
        for (action in actions) perform(action)
        if (event is VoiceMessageEvent.Closed) {
            // The microphone is off whatever state the recorder was in (the privacy property of leaving the screen);
            // the recogniser stays for a quick return, unless [Unload] follows.
            mic?.close()
            ticks.forEach { it.cancel() }
            ticks.clear()
            _ui.update { MessageUi() }
        }
    }

    /** Off the screen the recogniser has no job: free it, so no native model or microphone is held. */
    private fun unload() {
        mic?.release()
        mic = null
        micReady = false
    }

    private suspend fun perform(action: VoiceMessageAction) {
        when (action) {
            VoiceMessageAction.OpenMic -> openMic()
            VoiceMessageAction.CloseMic -> mic?.close()
            is VoiceMessageAction.Send -> onSend(action.bot, action.text)
            is VoiceMessageAction.KeepAsDraft -> onDraft(action.bot, action.text)
            is VoiceMessageAction.ScheduleTick -> {
                ticks.removeAll { !it.isActive }
                ticks += scope.launch {
                    delay((action.at - clock()).coerceAtLeast(0))
                    post { VoiceMessageEvent.Tick(it) }
                }
            }
        }
    }

    private suspend fun openMic() {
        val visit = generation
        val front = mic ?: newMic(listener).also { mic = it }
        if (!micReady) {
            _ui.update { it.copy(preparing = true) }
            micReady = front.prepare()
            _ui.update { it.copy(preparing = false) }
        }
        // The screen was left while the models loaded: the Closed event is next in the queue and frees them. No microphone.
        if (visit != generation) return
        // The models are not there (or can't load): the listener has already said why.
        if (!micReady || !front.open()) post { VoiceMessageEvent.MicStopped(it) }
    }

    companion object {
        /** The runtime for a conversation screen, on the real microphone. [scope] is cancelled by the caller. */
        fun create(
            context: Context,
            scope: CoroutineScope,
            onSend: (CallBot, String) -> Unit,
            onDraft: (CallBot, String) -> Unit,
            /** The engine chosen on the Feel page: the models recording needs are the call's, for that engine. */
            engine: VoiceEngine = VoiceEngine.Default,
        ): VoiceMessageRuntime {
            val start = SystemClock.elapsedRealtime()
            val clock = { SystemClock.elapsedRealtime() - start }
            return VoiceMessageRuntime(scope, clock, { listener -> FrontMic(context, scope, clock, listener, engine) }, onSend, onDraft)
        }

        /** A scope for a runtime that lives as long as a screen. */
        fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/** [VoiceFront], hands-free, as a [MessageMic]: it reports speech as it starts and ends and the phrase "send now". */
private class FrontMic(
    context: Context,
    scope: CoroutineScope,
    clock: () -> Long,
    private val listener: MicListener,
    engine: VoiceEngine,
) : MessageMic {
    private val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()

    private val front = VoiceFront(context.applicationContext, scope, clock, object : VoiceFront.Listener {
        override fun onModelsProgress(percent: Int) = listener.onModelsProgress(percent)

        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean): Boolean {
            // Voice messages never download behind Burooj's back on a metered network.
            listener.onNeedsDownload(bytes, mobile)
            return false
        }

        override fun onReady() { ready.complete(true) }
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) = listener.onSegment(startedAt, endedAt, transcript)
        override fun onEndOfTurn() = Unit
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) = Unit
        override fun onInterrupted(reason: String) = listener.onInterrupted()
        override fun onProblem(message: String) = listener.onProblem(message)
        override fun onSpeechStarted(at: Long) = listener.onSpeechStarted(at)
        override fun onKeyword(at: Long, keyword: Keyword) = listener.onKeyword(at, keyword)
    }, handsFree = true, engine = engine)

    override suspend fun prepare(): Boolean {
        front.prepare()
        // prepare() returns when the models are loaded (onReady came) or it gave up (consent refused, closed).
        return ready.isCompleted
    }

    override fun open(): Boolean = front.openGate()
    // Closing the microphone ends the recording, so what the recogniser half-heard is dropped with it.
    override fun close() = front.closeGate(dropTurn = true)
    override fun release() = front.close()
}
