package dev.burooj.cockpitradio.voice

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the speaking side reports to the player. */
interface SpeechListener {
    /** [utteranceId] finished, or was cut off. Exactly once per spoken reply. */
    fun onFinished(utteranceId: String)
    fun onNeedsDownload(bytes: Long, mobile: Boolean)
    fun onProblem(message: String)
}

/** The voice that speaks a reply: [VoiceFront] in production, a stand-in in tests. */
interface ReplyVoice {
    /** Gets the models and loads them; false when they can't be (the listener says why). */
    suspend fun prepare(): Boolean
    fun speak(utteranceId: String, text: String, voice: String)
    fun stop()
    fun release()
}

data class PlayerState(
    /** The message id being spoken now, or null. */
    val playing: String? = null,
    /** Why a reply could not be spoken, in plain words. */
    val notice: String? = null,
)

/**
 * Speaks voice replies (T-224), one after another in the order they were handed over, in the bot's voice.
 * Nothing is recorded or kept: the text goes in, sound comes out. [voiceFor] names the bot's voice for the
 * engine ("" for its default). [onIdle] runs each time the queue empties, so a foreground service can stop.
 */
class ReplyPlayer(
    private val scope: CoroutineScope,
    private val newVoice: (SpeechListener) -> ReplyVoice,
    private val voiceFor: suspend (botId: String) -> String,
    private val onIdle: () -> Unit = {},
    /** Told, in plain words, when a reply can't be spoken (the speech models aren't on the phone yet, playback failed). */
    private val onProblem: (String) -> Unit = {},
    private val finishTimeoutMs: Long = MAX_REPLY_MS,
) {
    private class Request(val botId: String, val messageId: String, val text: String, val epoch: Int)

    private val queue = Channel<Request>(Channel.UNLIMITED)
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    @Volatile private var voice: ReplyVoice? = null
    private var ready = false
    @Volatile private var finished: CompletableDeferred<String>? = null

    /** The bot whose reply the player is working on now (speaking it, or trying to), or null when idle. Read by a problem callback to say whose reply it was. */
    @Volatile var currentBotId: String? = null
        private set

    /** Bumped by [hush]: a request handed over before it is never spoken, even one already taken off the queue. */
    @Volatile private var epoch = 0

    /** Held by [hush] and by the moment a reply's voice is started, so a hush lands before the start (and nothing starts) or after it (and stops it), never between. */
    private val gate = Any()

    @Volatile private var working = false

    /** Nothing is playing, being prepared or waiting: a service holding the player has nothing left to keep it for. */
    val isIdle: Boolean get() = !working && queue.isEmpty

    private val listener = object : SpeechListener {
        override fun onFinished(utteranceId: String) { finished?.complete(utteranceId) }

        override fun onNeedsDownload(bytes: Long, mobile: Boolean) {
            say("The speech models aren't on this phone yet (about ${(bytes + 999_999) / 1_000_000} MB). Start a call once to get them.")
        }

        override fun onProblem(message: String) {
            say(message)
            finished?.complete("")
        }

        private fun say(notice: String) {
            _state.update { it.copy(notice = notice) }
            this@ReplyPlayer.onProblem(notice)
        }
    }

    private val worker = scope.launch {
        for (request in queue) {
            speak(request)
            // Idle once nothing else is waiting.
            if (queue.isEmpty) onIdle()
        }
    }

    /** Adds the reply to the queue; it plays when the ones before it are done. */
    fun play(botId: String, messageId: String, text: String) {
        if (text.isNotBlank()) queue.trySend(Request(botId, messageId, text, epoch))
    }

    /** Stops what is playing; replies still waiting go on after it. */
    fun skip() {
        voice?.stop()
    }

    /**
     * Stops what is playing and drops every reply still waiting (a call has started and has the audio). The dropped
     * replies stay in the conversation with their play buttons. Replies handed over later play as usual.
     */
    fun hush() {
        synchronized(gate) {
            epoch++
            while (queue.tryReceive().isSuccess) { /* drop it */ }
            finished?.complete("")
            voice?.stop()
        }
    }

    fun dismissNotice() = _state.update { it.copy(notice = null) }

    fun close() {
        queue.close()
        worker.cancel()
        voice?.release()
        voice = null
        _state.value = PlayerState()
    }

    private suspend fun speak(request: Request) {
        working = true
        try {
            speakNow(request)
        } finally {
            working = false
        }
    }

    private suspend fun speakNow(request: Request) {
        if (request.epoch != epoch) return
        currentBotId = request.botId
        val speaker = voice ?: newVoice(listener).also { voice = it }
        if (!ready) ready = speaker.prepare()
        if (!ready) return // the listener has said why
        val voiceName = voiceFor(request.botId)
        val done = CompletableDeferred<String>()
        // The check and the start are one step against a hush: a hush that came while the models loaded or the bot's voice
        // was looked up (it can take seconds over the network) means this reply is not spoken at all, and one that comes
        // after stops it. Starting a voice only hands work to another thread, so the hush waits microseconds.
        val started = synchronized(gate) {
            if (request.epoch != epoch) return@synchronized false
            finished = done
            _state.update { it.copy(playing = request.messageId, notice = null) }
            speaker.speak(request.messageId, request.text, voiceName)
            // A hush from inside the voice's own start (the same thread, so the gate lets it in) has stopped nothing yet: stop it now.
            if (request.epoch != epoch) speaker.stop()
            true
        }
        if (!started) return
        // A reply that never reports back must not hold up the ones behind it.
        withTimeoutOrNull(finishTimeoutMs) { done.await() }
        finished = null
        _state.update { it.copy(playing = null) }
    }

    companion object {
        /** Longest a single reply is given to play before the next one is taken. */
        const val MAX_REPLY_MS = 10 * 60_000L

        fun create(
            context: Context,
            scope: CoroutineScope,
            voiceFor: suspend (String) -> String,
            /** The engine Burooj chose on the Feel page, so replies use the models calls already fetched. */
            engine: VoiceEngine = VoiceEngine.Default,
            onIdle: () -> Unit = {},
            onProblem: (String) -> Unit = {},
        ): ReplyPlayer {
            val start = android.os.SystemClock.elapsedRealtime()
            val clock = { android.os.SystemClock.elapsedRealtime() - start }
            return ReplyPlayer(scope, { listener -> FrontVoice(context, scope, clock, listener, engine) }, voiceFor, onIdle, onProblem)
        }
    }
}

/** [VoiceFront] in push-to-talk form, used only for its voice. */
private class FrontVoice(
    context: Context,
    scope: CoroutineScope,
    clock: () -> Long,
    private val listener: SpeechListener,
    engine: VoiceEngine,
) : ReplyVoice {
    private val ready = CompletableDeferred<Boolean>()

    private val front = VoiceFront(context.applicationContext, scope, clock, object : VoiceFront.Listener {
        override fun onModelsProgress(percent: Int) = Unit

        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean): Boolean {
            // Replies never download models behind Burooj's back on a metered network.
            listener.onNeedsDownload(bytes, mobile)
            return false
        }

        override fun onReady() { ready.complete(true) }
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) = Unit
        override fun onEndOfTurn() = Unit
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {
            if (!started) listener.onFinished(utteranceId)
        }
        override fun onInterrupted(reason: String) = listener.onProblem("Playback was interrupted.")
        override fun onProblem(message: String) = listener.onProblem(message)
    }, engine = engine)

    override suspend fun prepare(): Boolean {
        front.prepare()
        return ready.isCompleted
    }

    override fun speak(utteranceId: String, text: String, voice: String) = front.speak(utteranceId, text, voice)
    override fun stop() = front.stopPlayback()
    override fun release() = front.close()
}

/**
 * Calls [hush] each time a call starts, and at once if one is already running: a reply must never go on speaking
 * once a call has the audio (and the call's microphone is open). Runs until its scope is cancelled.
 */
suspend fun hushWhileCallRuns(callRunning: kotlinx.coroutines.flow.Flow<Boolean>, hush: () -> Unit) {
    callRunning.collect { running -> if (running) hush() }
}

/**
 * Hushes the screen's own player when the screen is stopped (Burooj leaves the app): a reply this screen started must
 * not go on speaking in the background. Replies a push started belong to [ReplyPlaybackService], which goes on, as
 * designed. Returns the observer, for the caller to remove.
 */
fun hushWhenStopped(lifecycle: androidx.lifecycle.Lifecycle, hush: () -> Unit): androidx.lifecycle.LifecycleEventObserver =
    androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) hush() }
        .also { lifecycle.addObserver(it) }
