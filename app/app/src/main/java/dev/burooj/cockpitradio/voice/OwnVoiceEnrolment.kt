package dev.burooj.cockpitradio.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import audio.soniqo.speech.ModelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Enrolling Burooj's voice (T-216), for the Feel page's "Your voice" section.
 *
 * 1. The voice model (ReDimNet2-B6, 51 MB, hash-checked) downloads first if it isn't on the phone:
 *    at once on Wi-Fi or another unmetered network, only after he agrees on mobile data.
 * 2. He reads [Enrolment.PASSAGE] aloud. The microphone is set up as in a call (the voice-communication
 *    source with the echo canceller and noise suppressor), so the print is made on the path calls use.
 * 3. The reading becomes a print ([Enrolment.enrol]), which [store] keeps. The reading itself lives
 *    only in memory, is never written, and is cleared once the print is made.
 */
class OwnVoiceEnrolment(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: OwnVoiceStore = OwnVoiceStore.of(context),
    /** Downloads the voice model, reporting progress; tests pass a stand-in. */
    private val fetch: suspend (onProgress: (ModelManager.Progress) -> Unit) -> Unit =
        { ModelManager.ensureSpeakerEmbeddingModels(context, it) },
) {
    sealed interface Step {
        data object Idle : Step
        /** The model must download on a metered network: about [megabytes] MB. */
        data class AskDownload(val megabytes: Long, val mobile: Boolean) : Step
        data class Downloading(val percent: Int) : Step
        data object ReadyToRecord : Step
        data class Recording(val seconds: Float, val levelDb: Float) : Step
        data object Working : Step
        data class Failed(val message: String) : Step
    }

    private val _step = MutableStateFlow<Step>(Step.Idle)
    val step: StateFlow<Step> = _step.asStateFlow()

    private val _stored = MutableStateFlow(store.state())
    val stored: StateFlow<OwnVoiceStore.State> = _stored.asStateFlow()

    private var job: Job? = null
    @Volatile private var stopAsked = false

    /** Begin enrolling: the model first, if it isn't here. */
    fun start() {
        if (job?.isActive == true) return
        if (SpeakerPrint.ready(context)) {
            _step.value = Step.ReadyToRecord
            return
        }
        when (val network = SpeechModels.network(context)) {
            ModelNetwork.Unmetered -> download()
            else -> _step.value = Step.AskDownload((SpeakerPrint.DOWNLOAD_BYTES + 999_999) / 1_000_000, network == ModelNetwork.Mobile)
        }
    }

    /** He agreed to download the model on a metered network. */
    fun allowDownload() = download()

    private fun download() {
        // A second tap while it downloads starts nothing (PR #45 round 2, Hydrogen 4).
        if (job?.isActive == true) return
        _step.value = Step.Downloading(0)
        job = scope.launch(Dispatchers.IO) {
            try {
                fetch { p ->
                    if (p.totalBytes > 0) _step.value = Step.Downloading((p.totalBytesDownloaded * 100 / p.totalBytes).toInt().coerceIn(0, 100))
                }
                _step.value = Step.ReadyToRecord
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "own voice: the model didn't download (${e::class.simpleName})")
                _step.value = Step.Failed("The voice model didn't download: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Start reading the passage. The microphone permission must already be granted. */
    @SuppressLint("MissingPermission") // The section asks for RECORD_AUDIO before it calls this.
    fun record() {
        if (job?.isActive == true) return
        stopAsked = false
        job = scope.launch(Dispatchers.IO) {
            val reading = FloatArray(Enrolment.MAX_SAMPLES)
            var count = 0
            try {
                count = capture(reading)
                if (count < 0) return@launch
                _step.value = Step.Working
                val outcome = SpeakerPrint.load(context).use { Enrolment.enrol(reading.copyOf(count), it, System.currentTimeMillis()) }
                when (outcome) {
                    is Enrolment.Outcome.Enrolled -> {
                        store.save(outcome.profile)
                        _stored.value = store.state()
                        _step.value = Step.Idle
                        Log.i(TAG, "own voice: enrolled from %.1f s of speech".format(outcome.profile.speechSeconds))
                    }
                    is Enrolment.Outcome.Refused -> _step.value = Step.Failed(outcome.why)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "own voice: enrolment failed (${e::class.simpleName})")
                _step.value = Step.Failed("Enrolment failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                // The reading is never kept.
                reading.fill(0f)
            }
        }
    }

    /** He finished reading. */
    fun stop() {
        stopAsked = true
    }

    fun cancel() {
        job?.cancel()
        _step.value = Step.Idle
    }

    /** Remove his voice print: calls go back to working without the gate. */
    fun remove() {
        store.delete()
        _stored.value = store.state()
        _step.value = Step.Idle
    }

    /** Fills [into] from the microphone until he stops or it is full; the samples read, or -1 on failure. */
    @SuppressLint("MissingPermission")
    private suspend fun capture(into: FloatArray): Int = withContext(Dispatchers.IO) {
        val rate = AudioInput.SAMPLE_RATE
        val minBytes = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(minBytes, AudioInput.FRAME * 4) * 4)
                .build()
        } catch (e: Exception) {
            _step.value = Step.Failed("Microphone unavailable: ${e.message}")
            return@withContext -1
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            _step.value = Step.Failed("Microphone unavailable")
            return@withContext -1
        }
        val effects = buildList<AudioEffect> {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId)?.also { it.enabled = true; add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId)?.also { it.enabled = true; add(it) }
        }
        var count = 0
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                _step.value = Step.Failed("The microphone is in use elsewhere")
                return@withContext -1
            }
            val frame = FloatArray(AudioInput.FRAME)
            while (isActive && !stopAsked && count < into.size) {
                val read = record.read(frame, 0, minOf(frame.size, into.size - count), AudioRecord.READ_BLOCKING)
                if (read < 0) break
                System.arraycopy(frame, 0, into, count, read)
                count += read
                _step.value = Step.Recording(count / rate.toFloat(), Enrolment.level(frame, read))
            }
            frame.fill(0f)
        } finally {
            runCatching { record.stop() }
            effects.forEach { runCatching { it.release() } }
            record.release()
        }
        count
    }

    private companion object {
        const val TAG = "RadioOwnVoice"
    }
}
