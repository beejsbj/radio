package dev.burooj.cockpitradio.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import audio.soniqo.speech.PipelineMode
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceInEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Abstraction over Smart Turn so unit tests can drive exact prosody probabilities on the JVM.
 */
interface TurnScorer : AutoCloseable {
    fun completeProbability(audio: FloatArray): Float
}

/**
 * On-device [VoiceIn] backed by Silero VAD, Parakeet-EOU 120M INT8, and Smart Turn v3.2.
 *
 * - Speech recognition stays strictly on the phone; zero conversation audio is saved.
 * - No spoken words are ever written to logs (only turn IDs, lengths, timings, probabilities, levels).
 * - Loaded models stay resident when listening stops, because reloading takes seconds.
 * - Smart Turn v3.2 runs sequentially after Parakeet-EOU finishes each stretch (never concurrently).
 * - Mid-sentence pauses (including ~3 s thinking pauses) keep the same turn open via [TurnEndDecider].
 */
class RadioVoiceIn(
    private val context: Context,
    private val modelStore: SpeechModelStore = SpeechModels.store,
    private val captureSource: AudioCaptureSource = MicCapture,
    private val buildPipeline: (SpeechConfig) -> SpeechPipeline = { SpeechPipeline(it) },
    private val loadTurnScorer: (File) -> TurnScorer? = { file ->
        if (!file.isFile) {
            null
        } else {
            val model = TurnModel(file)
            object : TurnScorer {
                override fun completeProbability(audio: FloatArray): Float = model.completeProbability(audio)

                override fun close() = model.close()
            }
        }
    },
    private val hasMicPermission: () -> Boolean = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    },
    private val serviceControl: (Boolean) -> Unit = { running ->
        if (running) VoiceService.start(context) else VoiceService.stop(context)
    },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val inferenceDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val onTurnStats: ((TurnStats) -> Unit)? = null,
    private val ownVoiceAudible: () -> Boolean = { false },
) : VoiceIn {
    /** Non-sensitive timing/level metrics for diagnostics and proofs (no spoken words, no audio). */
    data class TurnStats(
        val turnId: String,
        val wordCount: Int,
        val charCount: Int,
        val pauseCount: Int,
        val lastSmartTurnP: Float?,
        val commitReason: TurnEndDecider.Reason,
        val peakAmplitude: Float,
        val rmsAmplitude: Float,
        val lastWordToFinalMs: Long,
        val lastSttMs: Float,
    )

    private val loadMutex = Mutex()
    private val nativeLock = ReentrantReadWriteLock()
    private var pipeline: SpeechPipeline? = null
    private var turnScorer: TurnScorer? = null
    private var pipelineStarted = false
    private val turnCounter = AtomicInteger(0)
    private val listening = AtomicBoolean(false)

    /** True while the speech recognition models are already resident in memory. */
    val modelsLoaded: Boolean
        get() = nativeLock.read { pipeline != null }

    /**
     * Explicit shutdown to free native model memory. Normal pause / stop of [listen] does NOT call
     * this so models remain warm.
     */
    fun releaseModels() {
        nativeLock.write {
            pipeline?.let {
                runCatching { it.stop() }
                runCatching { it.close() }
            }
            pipeline = null
            pipelineStarted = false
            turnScorer?.let { runCatching { it.close() } }
            turnScorer = null
        }
    }

    override fun listen(
        words: Boolean,
        audio: Boolean,
    ): Flow<VoiceInEvent> =
        callbackFlow {
            if (!hasMicPermission()) {
                trySend(
                    VoiceInEvent.Failed(
                        Failure(Failure.Kind.NOT_ALLOWED, "Microphone permission is needed to listen."),
                    ),
                )
                close()
                return@callbackFlow
            }
            if (!listening.compareAndSet(false, true)) {
                trySend(
                    VoiceInEvent.Failed(
                        Failure(Failure.Kind.BAD_REQUEST, "Radio is already listening."),
                    ),
                )
                close()
                return@callbackFlow
            }

            val serviceStopped = AtomicBoolean(false)
            fun stopServiceOnce() {
                if (serviceStopped.compareAndSet(false, true)) {
                    serviceControl(false)
                }
            }
            serviceControl(true)
            var session: AudioCaptureSession? = null
            var micJob: Job? = null
            var eventJob: Job? = null
            val turnAudio = TurnAudio(TurnModel.WINDOW)

            fun cleanUp() {
                micJob?.cancel()
                eventJob?.cancel()
                session?.close()
                stopServiceOnce()
                listening.set(false)
            }

            try {
                if (words) {
                    val prepared = ensureLoaded()
                    if (prepared != null) {
                        cleanUp()
                        trySend(VoiceInEvent.Failed(prepared))
                        close()
                        return@callbackFlow
                    }
                    nativeLock.write {
                        pipeline?.let {
                            if (!pipelineStarted) {
                                it.start()
                                pipelineStarted = true
                            } else {
                                runCatching { it.cancelCurrentTurn() }
                            }
                        }
                    }
                }

                session = captureSource.open(MicCapture.SAMPLE_RATE, MicCapture.FRAME_SIZE)
                if (session == null) {
                    cleanUp()
                    trySend(
                        VoiceInEvent.Failed(
                            Failure(Failure.Kind.OTHER, "The microphone is unavailable right now."),
                        ),
                    )
                    close()
                    return@callbackFlow
                }
                Log.i(TAG, "mic open")

                val state = TurnState()
                if (words) {
                    val activePipeline = nativeLock.read { pipeline }
                    if (activePipeline != null) {
                        eventJob =
                            launch(inferenceDispatcher) {
                                collectPipelineEvents(activePipeline, turnAudio, state, this@callbackFlow)
                            }
                    }
                }

                val openedSession = session
                micJob =
                    launch(ioDispatcher) {
                        val pcm16 = ShortArray(MicCapture.FRAME_SIZE)
                        val floatBuf = FloatArray(MicCapture.FRAME_SIZE)
                        val level = SpeechLevel()
                        var maxPeak = 0f
                        var sumRms = 0.0
                        var framesRead = 0L
                        while (isActive) {
                            val read = openedSession.read(pcm16)
                            if (read < 0) {
                                Log.w(TAG, "microphone read failed code=$read")
                                trySend(
                                    VoiceInEvent.Failed(
                                        Failure(Failure.Kind.OTHER, "The microphone stopped."),
                                    ),
                                )
                                close()
                                break
                            }
                            if (read == 0) continue

                            val peak = MicCapture.peak(pcm16, read)
                            val rms = MicCapture.rms(pcm16, read)
                            if (peak > maxPeak) maxPeak = peak
                            sumRms += rms
                            framesRead++
                            state.noteLevel(peak, rms)

                            if (audio) {
                                trySend(VoiceInEvent.Audio(AudioFrame(pcm16.copyOf(read), MicCapture.SAMPLE_RATE)))
                            }
                            if (words) {
                                // While Radio talks, recognition hears silence, so it never answers itself.
                                val deaf = ownVoiceAudible()
                                for (i in 0 until read) floatBuf[i] = if (deaf) 0f else pcm16[i] / 32768f
                                val frame = if (read == floatBuf.size) floatBuf.copyOf() else floatBuf.copyOf(read)
                                level.raise(frame)
                                turnAudio.append(frame, read)
                                try {
                                    nativeLock.read { pipeline?.pushAudio(frame) }
                                } catch (e: Exception) {
                                    Log.w(TAG, "recognition failed: ${e.javaClass.simpleName}")
                                    endWithFailedRecognition()
                                    break
                                }
                            }
                        }
                        if (framesRead > 0) {
                            Log.i(TAG, "mic closed frames=$framesRead peak=%.3f avgRms=%.4f".format(maxPeak, sumRms / framesRead))
                        }
                    }

                awaitClose {
                    micJob.cancel()
                    eventJob?.cancel()
                    state.cancelPending()
                    session.close()
                    if (words) {
                        // Keep models resident for the next turn; only cancel any half-finished utterance.
                        nativeLock.write { pipeline?.let { runCatching { it.cancelCurrentTurn() } } }
                    }
                    stopServiceOnce()
                    listening.set(false)
                }
            } catch (e: CancellationException) {
                cleanUp()
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "listen failed: ${e.javaClass.simpleName}")
                cleanUp()
                trySend(
                    VoiceInEvent.Failed(
                        Failure(Failure.Kind.OTHER, "Couldn't start listening: ${e.message ?: e.javaClass.simpleName}"),
                    ),
                )
                close()
            }
        }.buffer(Channel.UNLIMITED) // a slow collector must never lose a final Heard

    private suspend fun ensureLoaded(): Failure? =
        loadMutex.withLock {
            if (nativeLock.read { pipeline != null }) return null

            val dir =
                if (modelStore.isReady(context)) {
                    modelStore.modelDirOrNull(context)
                } else {
                    val consent = withContext(ioDispatcher) { modelStore.consentNeeded(context) }
                    if (consent != null) {
                        val mb = (consent.bytes + 999_999L) / 1_000_000L
                        val net = if (consent.mobile) "mobile data" else "a metered network"
                        return Failure(
                            Failure.Kind.OFFLINE,
                            "Speech models need Wi-Fi to download about $mb MB, or allow $net.",
                        )
                    }
                    try {
                        modelStore.fetch(context).await()
                    } catch (e: DownloadNeedsConsent) {
                        val mb = (e.bytes + 999_999L) / 1_000_000L
                        return Failure(
                            Failure.Kind.OFFLINE,
                            "Download paused on a metered network (about $mb MB needed).",
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "model download failed: ${e.javaClass.simpleName}")
                        return Failure(
                            Failure.Kind.OFFLINE,
                            "Couldn't download the speech models. Check your connection and try again.",
                        )
                    }
                } ?: return Failure(Failure.Kind.OTHER, "Speech models aren't available.")

            // Held here until installed: a cancelled load must still free its native memory.
            var builtPipeline: SpeechPipeline? = null
            var builtScorer: TurnScorer? = null
            return try {
                val startedAt = clockMs()
                withContext(ioDispatcher) {
                    builtPipeline =
                        buildPipeline(
                            SpeechConfig(
                                modelDir = dir,
                                ttsModel = DeviceModelPlatform.TTS_MODEL,
                                pipelineMode = PipelineMode.TRANSCRIBE_ONLY,
                                enableEnhancer = false,
                                continueAfterEou = true,
                                endOfSpeechSilenceSec = TurnEndDecider.VAD_PAUSE_MS / 1000f,
                                emitPartialTranscriptions = true,
                            ),
                        )
                }
                withContext(ioDispatcher) {
                    builtScorer =
                        runCatching { loadTurnScorer(File(dir, TurnModel.FILE)) }
                            .onFailure { Log.w(TAG, "Smart Turn unavailable: ${it.javaClass.simpleName}") }
                            .getOrNull()
                }
                nativeLock.write {
                    pipeline = builtPipeline
                    pipelineStarted = false
                    turnScorer = builtScorer
                }
                Log.i(TAG, "speech models loaded in ${clockMs() - startedAt} ms (smartTurn=${builtScorer != null})")
                builtPipeline = null
                builtScorer = null
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "speech model load failed: ${e.javaClass.simpleName}: ${e.message}")
                Failure(Failure.Kind.OTHER, "Couldn't load the speech models: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                builtPipeline?.let { runCatching { it.close() } }
                builtScorer?.let { runCatching { it.close() } }
            }
        }

    private suspend fun ProducerScope<VoiceInEvent>.collectPipelineEvents(
        activePipeline: SpeechPipeline,
        turnAudio: TurnAudio,
        state: TurnState,
        scope: ProducerScope<VoiceInEvent>,
    ) {
        activePipeline.events.collect { event ->
            when (event) {
                is SpeechEvent.SpeechStarted -> {
                    val now = clockMs()
                    val isNewTurn = state.onSpeechStarted(now)
                    if (isNewTurn) {
                        val turnId = "turn-${turnCounter.incrementAndGet()}"
                        state.currentTurnId = turnId
                        Log.i(TAG, "speech started turn=$turnId")
                        scope.trySend(VoiceInEvent.SpeechStarted(turnId))
                    } else {
                        Log.i(TAG, "speech resumed turn=${state.currentTurnId} pauses=${state.pauseCount}")
                    }
                }

                is SpeechEvent.SpeechEnded -> {
                    val now = clockMs()
                    val pauseAt = (now - TurnEndDecider.VAD_PAUSE_MS).coerceAtLeast(0L)
                    state.onSpeechEnded(pauseAt, turnAudio.snapshot())
                    Log.i(TAG, "pause turn=${state.currentTurnId} count=${state.pauseCount}")
                }

                is SpeechEvent.PartialTranscription -> {
                    val turnId = state.currentTurnId ?: return@collect
                    val combined = TurnEndDecider.joinStretches(state.accumulatedText, event.text)
                    if (combined.isNotEmpty() && combined != state.lastEmittedPartial) {
                        state.lastEmittedPartial = combined
                        scope.trySend(VoiceInEvent.Heard(turnId, combined, final = false))
                    }
                }

                is SpeechEvent.TranscriptionCompleted -> {
                    val now = clockMs()
                    val stretchText = event.text.trim()
                    val turnId =
                        state.currentTurnId ?: run {
                            // Defensive: if a native implementation emitted a completed transcript without
                            // a preceding SpeechStarted, open a turn now so the contract order still holds.
                            val id = "turn-${turnCounter.incrementAndGet()}"
                            state.currentTurnId = id
                            scope.trySend(VoiceInEvent.SpeechStarted(id))
                            id
                        }
                    state.lastSttMs = event.sttMs
                    if (stretchText.isNotEmpty()) {
                        state.accumulatedText = TurnEndDecider.joinStretches(state.accumulatedText, stretchText)
                        state.lastEmittedPartial = state.accumulatedText
                        scope.trySend(VoiceInEvent.Heard(turnId, state.accumulatedText, final = false))
                    }

                    val generation = state.pauseGeneration
                    val snapshot = state.pendingTurnAudio
                    val pauseAt = state.lastPauseAtMs ?: (now - TurnEndDecider.VAD_PAUSE_MS)
                    state.pendingTurnAudio = null

                    // Smart Turn runs strictly AFTER Parakeet-EOU finishes this stretch (never concurrently).
                    val smartTurnP =
                        if (snapshot != null && state.accumulatedText.isNotEmpty()) {
                            val scoreStart = clockMs()
                            val p =
                                try {
                                    nativeLock.read { turnScorer?.completeProbability(snapshot) }
                                } catch (e: Exception) {
                                    Log.w(TAG, "smart turn failed: ${e.javaClass.simpleName}")
                                    null
                                }
                            if (p != null) {
                                Log.i(TAG, "smartTurn turn=$turnId p=%.3f in ${clockMs() - scoreStart} ms".format(p))
                            }
                            p
                        } else {
                            null
                        }

                    // If the user resumed speaking while Smart Turn ran, do not schedule a commit.
                    if (state.pauseGeneration != generation || state.currentTurnId != turnId) return@collect
                    state.lastSmartTurnP = smartTurnP

                    val decision = TurnEndDecider.decide(state.accumulatedText, smartTurnP)
                    val elapsedSincePause = (clockMs() - pauseAt).coerceAtLeast(0L)
                    val remainingMs = (decision.waitMoreMs - elapsedSincePause).coerceAtLeast(0L)
                    Log.i(
                        TAG,
                        "turnEval turn=$turnId chars=${state.accumulatedText.length} reason=${decision.reason} waitMs=$remainingMs",
                    )

                    state.scheduleCommit(
                        scope.launch(inferenceDispatcher) {
                            delay(remainingMs)
                            val final = state.commit(turnId, generation) ?: return@launch
                            turnAudio.reset()
                            val finalWaitMs = (clockMs() - (final.pauseAtMs ?: clockMs())).coerceAtLeast(0L)
                            Log.i(
                                TAG,
                                "turnFinal turn=$turnId words=${wordCount(final.text)} chars=${final.text.length} " +
                                    "pauses=${final.pauseCount} reason=${decision.reason} waitMs=$finalWaitMs " +
                                    "sttMs=%.0f peak=%.3f".format(final.sttMs, final.peak),
                            )
                            onTurnStats?.invoke(
                                TurnStats(
                                    turnId = turnId,
                                    wordCount = wordCount(final.text),
                                    charCount = final.text.length,
                                    pauseCount = final.pauseCount,
                                    lastSmartTurnP = smartTurnP,
                                    commitReason = decision.reason,
                                    peakAmplitude = final.peak,
                                    rmsAmplitude = final.rms,
                                    lastWordToFinalMs = finalWaitMs,
                                    lastSttMs = final.sttMs,
                                ),
                            )
                            scope.trySend(VoiceInEvent.Heard(turnId, final.text, final = true))
                        },
                    )
                }

                is SpeechEvent.Error -> {
                    // No transcript follows an error, so say so instead of leaving the turn open.
                    Log.w(TAG, "pipeline error: ${event.message}")
                    state.cancelPending()
                    scope.endWithFailedRecognition()
                }

                else -> Unit
            }
        }
    }

    private fun ProducerScope<VoiceInEvent>.endWithFailedRecognition() {
        trySend(VoiceInEvent.Failed(Failure(Failure.Kind.OTHER, "Couldn't make out the words. Try again.")))
        close()
    }

    private fun wordCount(text: String): Int {
        val trimmed = text.trim()
        return if (trimmed.isEmpty()) 0 else trimmed.split(WHITESPACE).size
    }

    private class CommittedTurn(
        val text: String,
        val pauseCount: Int,
        val pauseAtMs: Long?,
        val sttMs: Float,
        val peak: Float,
        val rms: Float,
    )

    private class TurnState {
        @Volatile
        var currentTurnId: String? = null

        @Volatile
        var accumulatedText: String = ""

        @Volatile
        var lastEmittedPartial: String = ""

        @Volatile
        var pauseCount: Int = 0

        @Volatile
        var pauseGeneration: Long = 0L

        @Volatile
        var lastPauseAtMs: Long? = null

        @Volatile
        var pendingTurnAudio: FloatArray? = null

        @Volatile
        var lastSmartTurnP: Float? = null

        @Volatile
        var lastSttMs: Float = 0f

        private var peakAmplitude = 0f
        private var rmsSum = 0.0
        private var rmsCount = 0L
        private var commitJob: Job? = null

        @Synchronized
        fun noteLevel(
            peak: Float,
            rms: Float,
        ) {
            if (currentTurnId == null) return
            if (peak > peakAmplitude) peakAmplitude = peak
            rmsSum += rms
            rmsCount++
        }

        @Synchronized
        fun onSpeechStarted(nowMs: Long): Boolean {
            pauseGeneration++
            commitJob?.cancel()
            commitJob = null
            val isNew = currentTurnId == null
            if (isNew) {
                accumulatedText = ""
                lastEmittedPartial = ""
                pauseCount = 0
                lastPauseAtMs = null
                pendingTurnAudio = null
                lastSmartTurnP = null
                lastSttMs = 0f
                peakAmplitude = 0f
                rmsSum = 0.0
                rmsCount = 0L
            }
            return isNew
        }

        @Synchronized
        fun onSpeechEnded(
            pauseAtMs: Long,
            audio: FloatArray,
        ) {
            pauseCount++
            pauseGeneration++
            lastPauseAtMs = pauseAtMs
            pendingTurnAudio = audio
        }

        @Synchronized
        fun scheduleCommit(job: Job) {
            commitJob?.cancel()
            commitJob = job
        }

        @Synchronized
        fun cancelPending() {
            commitJob?.cancel()
            commitJob = null
        }

        @Synchronized
        fun commit(
            turnId: String,
            generation: Long,
        ): CommittedTurn? {
            if (currentTurnId != turnId || pauseGeneration != generation) return null
            val avgRms = if (rmsCount > 0) (rmsSum / rmsCount).toFloat() else 0f
            val committed =
                CommittedTurn(
                    text = accumulatedText.trim(),
                    pauseCount = pauseCount,
                    pauseAtMs = lastPauseAtMs,
                    sttMs = lastSttMs,
                    peak = peakAmplitude,
                    rms = avgRms,
                )
            currentTurnId = null
            accumulatedText = ""
            lastEmittedPartial = ""
            pauseCount = 0
            lastPauseAtMs = null
            pendingTurnAudio = null
            commitJob = null
            return committed
        }
    }

    private companion object {
        const val TAG = "RadioVoiceIn"
        val WHITESPACE = Regex("""\s+""")
    }
}
