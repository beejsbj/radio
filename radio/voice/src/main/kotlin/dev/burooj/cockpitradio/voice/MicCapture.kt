package dev.burooj.cockpitradio.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 16 kHz mono 16-bit PCM microphone capture. Audio stays in memory only and is never written to disk.
 *
 * Uses [MediaRecorder.AudioSource.VOICE_RECOGNITION] by default so Android's aggressive echo-canceler
 * and noise-gate processing does not swallow normal room speech or speaker audio when no call route
 * is active (a known Galaxy S10 trap with `VOICE_COMMUNICATION`).
 */
interface AudioCaptureSource {
    fun open(
        sampleRate: Int = MicCapture.SAMPLE_RATE,
        frameSize: Int = MicCapture.FRAME_SIZE,
    ): AudioCaptureSession?
}

interface AudioCaptureSession : AutoCloseable {
    /** Reads up to `buffer.size` PCM16 samples; returns sample count or a negative AudioRecord error code. */
    fun read(buffer: ShortArray): Int

    /** When sample number [frame] since opening reached the microphone, on the [System.nanoTime] clock. */
    fun capturedAtNanos(frame: Long): Long? = null
}

object MicCapture : AudioCaptureSource {
    const val SAMPLE_RATE = 16_000
    const val FRAME_SIZE = 512 // 32 ms at 16 kHz (matches Silero VAD window)

    @Volatile
    var useVoiceCommunication: Boolean = false

    @SuppressLint("MissingPermission")
    override fun open(
        sampleRate: Int,
        frameSize: Int,
    ): AudioCaptureSession? {
        val minBytes =
            AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val bufferBytes = maxOf(minBytes, frameSize * 2 * 4) * 2
        val source =
            if (useVoiceCommunication) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
        val record =
            try {
                AudioRecord
                    .Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    ).setBufferSizeInBytes(bufferBytes)
                    .build()
            } catch (_: SecurityException) {
                return null
            } catch (_: UnsupportedOperationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        val effects =
            if (useVoiceCommunication) {
                buildList<AudioEffect> {
                    if (AcousticEchoCanceler.isAvailable()) {
                        AcousticEchoCanceler.create(record.audioSessionId)?.also {
                            it.enabled = true
                            add(it)
                        }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        NoiseSuppressor.create(record.audioSessionId)?.also {
                            it.enabled = true
                            add(it)
                        }
                    }
                }
            } else {
                emptyList()
            }
        try {
            record.startRecording()
        } catch (_: IllegalStateException) {
            effects.forEach { runCatching { it.release() } }
            record.release()
            return null
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            effects.forEach { runCatching { it.release() } }
            record.release()
            return null
        }
        return PlatformAudioSession(record, effects)
    }

    /** Root-mean-square amplitude in [0, 1] for level diagnostics only. */
    fun rms(
        samples: ShortArray,
        count: Int = samples.size,
    ): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i] / 32768.0
            sum += v * v
        }
        return sqrt(sum / count).toFloat()
    }

    /** Peak absolute amplitude in [0, 1] for level diagnostics only. */
    fun peak(
        samples: ShortArray,
        count: Int = samples.size,
    ): Float {
        var max = 0
        for (i in 0 until count) {
            val a = abs(samples[i].toInt())
            if (a > max) max = a
        }
        return max / 32768f
    }
}

private class PlatformAudioSession(
    private val record: AudioRecord,
    private val effects: List<AudioEffect>,
) : AudioCaptureSession {
    @Volatile
    private var closed = false

    override fun read(buffer: ShortArray): Int {
        if (closed) return 0
        return try {
            record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
        } catch (_: IllegalStateException) {
            -1
        }
    }

    private val stamp = AudioTimestamp()

    override fun capturedAtNanos(frame: Long): Long? {
        if (closed) return null
        val ok = runCatching { record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) }.getOrDefault(AudioRecord.ERROR)
        if (ok != AudioRecord.SUCCESS) return null
        return stamp.nanoTime + (frame - stamp.framePosition) * 1_000_000_000L / record.sampleRate
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { record.stop() }
        effects.forEach { runCatching { it.release() } }
        runCatching { record.release() }
    }
}
