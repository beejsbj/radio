package dev.burooj.cockpitradio.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import audio.soniqo.speech.PipelineMode
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * The audio front (spec: Audio front) for a push-to-talk call, on soniqo's speech SDK: Silero VAD
 * and Parakeet-EOU recognise speech, and [engine] (Kokoro or Supertonic) speaks.
 *
 * - The microphone runs only while the gate is open, on the voice-communication source with the
 *   platform's echo canceller and noise suppressor.
 * - When the gate shuts, the front flushes the recogniser, waits for the last transcript, and then
 *   reports [Listener.onSegment] for each recognised stretch and always [Listener.onEndOfTurn],
 *   even when something failed, so the call never waits for a turn that can't come.
 * - Every [speak] ends in exactly one [Listener.onPlayback] with started = false.
 * - Losing audio focus, or a phone call starting, stops playback and reports
 *   [Listener.onInterrupted], so the runtime can shut the gate.
 * - Audio lives only in memory on its way through. Nothing is written anywhere.
 *
 * Threading: the public methods are called from the call runtime's one serial queue. The native
 * pipeline is shared with background jobs (the microphone loop, the flush after the gate shuts,
 * synthesis), so every call into it goes through [withPipeline], under a read lock; [close] frees
 * it only under the write lock, once those calls have returned. It never touches a freed pipeline.
 *
 * Times passed to the listener come from [clock], the call's own elapsed-time clock.
 */
class VoiceFront(
    private val context: Context,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val listener: Listener,
    private val engine: VoiceEngine = VoiceEngine.Default,
) {
    interface Listener {
        fun onModelsProgress(percent: Int)
        /** The models must be fetched on a metered network: [bytes] is roughly how much. True to go ahead. */
        suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean): Boolean
        fun onReady()
        fun onSegment(startedAt: Long, endedAt: Long, transcript: String)
        fun onEndOfTurn()
        fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean)
        /** Something outside the call took the audio (a phone call, another app). */
        fun onInterrupted(reason: String)
        fun onProblem(message: String)
    }

    // The native pipeline and the lock that guards its lifetime (see the class comment).
    private val native = ReentrantReadWriteLock()
    private var pipeline: SpeechPipeline? = null
    @Volatile private var closing = false

    // Which voices of [engine] are on disk, known once the models are (see [speak]).
    @Volatile private var voices: VoiceChoice? = null

    private var record: AudioRecord? = null
    private var effects: List<AudioEffect> = emptyList()
    private var micJob: Job? = null
    private var closeJob: Job? = null
    @Volatile private var gateOpen = false

    // What the recogniser has produced since the gate last opened.
    private val segments = mutableListOf<Triple<Long, Long, String>>()
    @Volatile private var speechStartedAt: Long? = null
    @Volatile private var lastEngineEventAt = 0L

    @Volatile private var track: AudioTrack? = null
    private val playingId = AtomicReference<String?>(null)
    private var speakJob: Job? = null
    private val audio = context.getSystemService(AudioManager::class.java)
    @Volatile private var focus: AudioFocusRequest? = null

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        // A phone call ringing or answered. Not MODE_IN_COMMUNICATION: that can follow Radio's own
        // voice-communication capture, and other apps' calls take audio focus anyway.
        if (mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL) {
            interrupt("Paused for a phone call")
        }
    }

    private fun <T> withPipeline(block: (SpeechPipeline) -> T): T? = native.read { pipeline?.let(block) }

    /**
     * Get the models (asking first on a metered network), load them and start the recogniser. If
     * the call ends meanwhile, the download carries on ([SpeechModels]) and nothing is loaded.
     */
    suspend fun prepare() {
        try {
            if (!SpeechModels.downloading(engine)) {
                val needed = withContext(Dispatchers.IO) { SpeechModels.bytesToFetch(context, engine) }
                val network = SpeechModels.network(context)
                if (needed > 0 && network != SpeechModels.Network.Unmetered &&
                    !listener.onDownloadNeedsConsent(needed, mobile = network == SpeechModels.Network.Mobile)
                ) {
                    return
                }
            }
            val download = SpeechModels.fetch(context, engine)
            val progress = scope.launch { SpeechModels.percent(engine).collect { listener.onModelsProgress(it) } }
            val dir = try { download.await() } finally { progress.cancel() }
            if (closing) return
            // The constructor can't be interrupted, and withContext throws CancellationException once it
            // returns if the call has ended meanwhile, which would drop the finished pipeline unfreed.
            var built: SpeechPipeline? = null
            try {
                withContext(Dispatchers.IO) {
                    built = SpeechPipeline(
                        SpeechConfig(
                            modelDir = dir,
                            ttsModel = engine.model,
                            pipelineMode = PipelineMode.TRANSCRIBE_ONLY,
                            enableEnhancer = false,
                            // Push-to-talk ends the turn, not a pause: keep decoding across sentence ends.
                            continueAfterEou = true,
                            endOfSpeechSilenceSec = 0.8f,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                built?.close()
                throw e
            }
            val p = built ?: return
            voices = VoiceChoice(VoiceAssets.availableVoices(engine, File(dir))) { Log.w(TAG, it) }
            // close() may have run while the pipeline was being built: then free it here.
            val kept = native.write { if (closing) false else true.also { pipeline = p } }
            if (!kept) {
                p.close()
                return
            }
            scope.launch { collect(p) }
            withPipeline { it.start() }
            if (closing) return
            audio.addOnModeChangedListener(context.mainExecutor, modeListener)
            listener.onReady()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "speech models failed", e)
            listener.onProblem("Speech models failed to load: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun collect(p: SpeechPipeline) {
        p.events.collect { event ->
            when (event) {
                is SpeechEvent.SpeechStarted -> {
                    lastEngineEventAt = clock()
                    if (speechStartedAt == null) speechStartedAt = clock()
                }
                is SpeechEvent.SpeechEnded, is SpeechEvent.PartialTranscription -> lastEngineEventAt = clock()
                is SpeechEvent.TranscriptionCompleted -> {
                    val now = clock()
                    lastEngineEventAt = now
                    val text = event.text.trim()
                    if (text.isNotEmpty()) synchronized(segments) { segments += Triple(speechStartedAt ?: now, now, text) }
                    speechStartedAt = null
                }
                is SpeechEvent.Error -> Log.w(TAG, "pipeline: ${event.message}")
                else -> Unit
            }
        }
    }

    /**
     * Open the gate: start the microphone and feed the recogniser. False, with the reason reported,
     * when it can't; the runtime then shuts the gate again.
     */
    @SuppressLint("MissingPermission") // CallScreen asks for RECORD_AUDIO before the first press.
    fun openGate(): Boolean {
        if (closing) return false
        if (gateOpen) return true
        if (closeJob?.isActive == true) return false.also { listener.onProblem("Still hearing your last turn") }
        if (withPipeline { true } != true) return false.also { listener.onProblem("Speech isn't ready yet") }
        synchronized(segments) { segments.clear() }
        speechStartedAt = null
        val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val r = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, FRAME * 4) * 4)
                .build()
        } catch (e: Exception) {
            return false.also { listener.onProblem("Microphone unavailable: ${e.message}") }
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            return false.also { listener.onProblem("Microphone unavailable") }
        }
        val fx = buildList<AudioEffect> {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.also { it.enabled = true; add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.also { it.enabled = true; add(it) }
        }
        try {
            r.startRecording()
        } catch (e: IllegalStateException) {
            fx.forEach { it.release() }
            r.release()
            return false.also { listener.onProblem("Microphone unavailable: ${e.message}") }
        }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            // Another app (a phone call) holds the microphone.
            fx.forEach { it.release() }
            r.release()
            return false.also { listener.onProblem("The microphone is in use elsewhere") }
        }
        record = r
        effects = fx
        gateOpen = true
        micJob = scope.launch(Dispatchers.IO) {
            val buf = FloatArray(FRAME)
            while (isActive && gateOpen) {
                val read = try {
                    r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                } catch (_: IllegalStateException) {
                    break
                }
                if (read < 0) {
                    // ERROR_DEAD_OBJECT and friends: the microphone is gone (a call took it, a
                    // headset dropped). Stop instead of spinning, and let the runtime shut the gate.
                    if (gateOpen && !closing) listener.onInterrupted("The microphone stopped (error $read)")
                    break
                }
                if (read > 0) withPipeline { it.pushAudio(if (read == buf.size) buf else buf.copyOf(read)) } ?: break
            }
        }
        return true
    }

    /**
     * Shut the gate: stop the microphone, flush the recogniser with silence so it closes the open
     * utterance, wait for the last transcript, then report the turn. Reports the end of the turn
     * even when the gate wasn't open or something fails.
     * Approach adapted from soniqo speech-android's OverlayBubbleService (Apache-2.0).
     */
    fun closeGate() {
        if (!gateOpen) {
            if (!closing) listener.onEndOfTurn()
            return
        }
        gateOpen = false
        val r = record
        val fx = effects
        val mic = micJob
        record = null
        effects = emptyList()
        micJob = null
        closeJob = scope.launch(Dispatchers.IO) {
            try {
                // stop() makes a blocking read return, so the microphone loop ends promptly.
                runCatching { r?.stop() }
                val micDone = withTimeoutOrNull(MIC_STOP_TIMEOUT_MS) { mic?.join() } != null
                if (micDone) {
                    fx.forEach { runCatching { it.release() } }
                    r?.release()
                } else {
                    Log.w(TAG, "microphone loop didn't stop; leaving its recorder unreleased")
                }
                val silence = FloatArray(FRAME)
                repeat(SILENCE_FRAMES) { withPipeline { it.pushAudio(silence) } ?: return@launch }
                val flushedAt = clock()
                while (clock() - flushedAt < SETTLE_TIMEOUT_MS) {
                    val quiet = clock() - maxOf(lastEngineEventAt, flushedAt) >= QUIET_MS
                    val busy = speechStartedAt != null || withPipeline { it.state == PipelineState.Transcribing } == true
                    if (quiet && !busy) break
                    delay(50)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "flushing the turn failed", e)
            } finally {
                val heard = synchronized(segments) { segments.toList().also { segments.clear() } }
                if (!closing) {
                    heard.forEach { (from, to, text) -> listener.onSegment(from, to, text) }
                    listener.onEndOfTurn()
                }
            }
        }
    }

    /**
     * Speak [text] in [voice] (a voice id of [engine]; empty for the engine's default). A voice that
     * isn't available on this phone is spoken in the engine's default voice instead.
     */
    fun speak(utteranceId: String, text: String, voice: String) {
        stopPlayback()
        if (closing) return
        playingId.set(utteranceId)
        speakJob = scope.launch(Dispatchers.IO) {
            var t: AudioTrack? = null
            var frames = 0L
            var sampleRate = 0
            var failed: String? = null
            try {
                if (!requestFocus()) {
                    failed = "Another app has the audio"
                    return@launch
                }
                // A voice the engine hasn't got is spoken in its default, never failed or left silent.
                val speakIn = voices?.resolve(voice) ?: ""
                val ran = withPipeline { p ->
                    p.synthesizeStreaming(text, "en", speakIn) { chunk, _ ->
                        if (playingId.get() != utteranceId || failed != null) return@synthesizeStreaming
                        val tr = t ?: newTrack(chunk.sampleRate).also {
                            t = it
                            track = it
                            sampleRate = chunk.sampleRate
                            it.play()
                            listener.onPlayback(utteranceId, started = true, finished = false)
                        }
                        val written = tr.write(chunk.pcm16, 0, chunk.pcm16.size)
                        if (written < 0) {
                            // The output went away (dead object, a call took it): stop synthesising
                            // rather than wait for audio that will never play.
                            failed = "Audio output failed (error $written)"
                            runCatching { p.cancelSynthesis() }
                        } else {
                            frames += written / 2
                        }
                    }
                }
                if (ran == null) return@launch
                // Let the buffered tail play out, but never wait longer than it could take.
                val tr = t ?: return@launch
                val deadline = clock() + frames * 1_000 / maxOf(sampleRate, 1) + DRAIN_MARGIN_MS
                while (isActive && playingId.get() == utteranceId && failed == null &&
                    tr.playState == AudioTrack.PLAYSTATE_PLAYING && tr.playbackHeadPosition < frames && clock() < deadline
                ) {
                    delay(40)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = e.message ?: e.javaClass.simpleName
            } finally {
                t?.let { runCatching { it.pause(); it.flush() }; it.release() }
                if (track === t) track = null
                abandonFocus()
                // Exactly one end report per utterance: here, unless stopPlayback already made it.
                if (playingId.compareAndSet(utteranceId, null)) {
                    failed?.let { if (!closing) listener.onProblem("Couldn't speak the reply: $it") }
                    listener.onPlayback(utteranceId, started = false, finished = true)
                }
            }
        }
    }

    fun stopPlayback() {
        val id = playingId.getAndSet(null) ?: return
        withPipeline { runCatching { it.cancelSynthesis() } }
        runCatching { track?.pause(); track?.flush() }
        speakJob?.cancel()
        listener.onPlayback(id, started = false, finished = false)
    }

    /** Something else took the audio: stop speaking and ask the runtime to shut the gate. */
    private fun interrupt(reason: String) {
        if (closing) return
        stopPlayback()
        if (gateOpen) listener.onInterrupted(reason)
    }

    /**
     * End the call's audio. Stops the microphone and synthesis at once; the native pipeline is freed
     * once every call into it has returned (on [cleanup], since the call's scope is cancelled next).
     */
    fun close() {
        if (closing) return
        closing = true
        gateOpen = false
        playingId.set(null)
        withPipeline { runCatching { it.cancelSynthesis() } }
        runCatching { track?.pause(); track?.flush() }
        val r = record
        val fx = effects
        record = null
        effects = emptyList()
        runCatching { r?.stop() }
        runCatching { audio.removeOnModeChangedListener(modeListener) }
        val jobs = listOfNotNull(micJob, closeJob, speakJob)
        cleanup.launch {
            val done = withTimeoutOrNull(CLOSE_TIMEOUT_MS) { jobs.joinAll() } != null
            if (done) {
                fx.forEach { runCatching { it.release() } }
                r?.release()
            }
            val lock = native.writeLock()
            if (lock.tryLock(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                try {
                    pipeline?.let { runCatching { it.stop() }; it.close() }
                    pipeline = null
                } finally {
                    lock.unlock()
                }
            } else {
                // Freeing it now could crash in native code; leaking one pipeline is the lesser harm.
                Log.e(TAG, "a native speech call is still running; leaving the pipeline unfreed")
            }
            abandonFocus()
        }
    }

    private fun newTrack(sampleRate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(PLAYBACK)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(min * 4)
            .build()
    }

    /** Ask for transient focus; losing it (a call, another app) stops the reply. */
    private fun requestFocus(): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(PLAYBACK)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    interrupt("Another app took the audio")
                }
            }
            .build()
        focus = request
        return audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }

    private companion object {
        const val TAG = "RadioVoiceFront"
        const val SAMPLE_RATE = 16_000
        const val FRAME = 512
        const val SILENCE_FRAMES = 40 // 1.3 s, longer than the 0.8 s end-of-speech silence
        const val QUIET_MS = 400L
        const val SETTLE_TIMEOUT_MS = 6_000L
        const val MIC_STOP_TIMEOUT_MS = 1_000L
        const val DRAIN_MARGIN_MS = 2_000L
        const val CLOSE_TIMEOUT_MS = 5_000L

        /** Where audio is freed after a call ends; it outlives the call's own scope. */
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Media usage, so replies follow the media volume and route to a headset or the car.
        // T-217 revisits routing and ducking for barge-in.
        val PLAYBACK: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
