package dev.burooj.cockpitradio.wake

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import dev.burooj.cockpitradio.call.WakeCapture
import dev.burooj.cockpitradio.call.WakeTarget
import dev.burooj.cockpitradio.voice.AudioInput

/**
 * The microphone, for wake listening: 16 kHz mono float audio read straight into the keyword spotter and
 * dropped. Nothing is written anywhere, no transcript exists, and the only output is "the phrase for bot X
 * was heard". Android shows its microphone indicator while this is open; Radio does not hide it.
 *
 * This is one of only two places in Radio that create an [AudioRecord] (the other is the call's
 * `VoiceFront`; `MicCaptureSitesTest` keeps it so), and the only caller of [open] is the
 * [dev.burooj.cockpitradio.call.WakeListener], which opens it only when
 * [dev.burooj.cockpitradio.call.ListeningPolicy] says so.
 */
internal class MicCapture(
    private val record: Recorder,
    private val spotter: Spotting,
    private val onHit: (MicCapture, WakeTarget) -> Unit,
    private val onStopped: (MicCapture) -> Unit,
) : WakeCapture {
    /** What [MicCapture] needs of an [AudioRecord]; a test gives it a fake one. */
    interface Recorder {
        fun start()
        fun read(frame: FloatArray): Int
        fun stop()
        fun release()
    }

    /** What it needs of [WakeSpotter]. */
    interface Spotting {
        fun push(samples: FloatArray, count: Int): List<WakeTarget>
        fun reset()
    }

    @Volatile private var running = true
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    private val thread = Thread(::loop, "radio-wake").apply { isDaemon = true }

    fun begin() = thread.start()

    private fun loop() {
        try {
            val frame = FloatArray(AudioInput.FRAME)
            record.start()
            while (running) {
                val n = record.read(frame)
                if (n <= 0) {
                    if (running) Log.w(TAG, "microphone read returned $n; wake listening stops")
                    break
                }
                val heard = try {
                    spotter.push(frame, n)
                } catch (e: Exception) {
                    Log.e(TAG, "keyword spotter failed", e)
                    break
                }
                // One hit wakes one call; the listener closes this capture from inside onHit.
                heard.firstOrNull()?.let { onHit(this, it) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "microphone failed", e)
        } finally {
            // However the loop ended, the microphone goes back. If nobody asked for that, say so, so the
            // listener doesn't believe it is still listening (PR #37 round 2).
            val byItself = running
            running = false
            release()
            if (byItself) onStopped(this)
        }
    }

    private fun release() {
        if (!finished.compareAndSet(false, true)) return
        runCatching { record.stop() }
        runCatching { record.release() }
        runCatching { spotter.reset() }
    }

    override fun close() {
        running = false
        if (Thread.currentThread() != thread) runCatching { thread.join(1_000) }
        release()
    }

    companion object {
        private const val TAG = "RadioWake"

        /** The open capture, listening; null when Android refuses the microphone (no permission, or another app has it). */
        fun open(spotter: Spotting, onHit: (MicCapture, WakeTarget) -> Unit, onStopped: (MicCapture) -> Unit): MicCapture? {
            val bytes = maxOf(
                AudioRecord.getMinBufferSize(AudioInput.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT),
                AudioInput.FRAME * 4 * 4,
            )
            val record = try {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(AudioInput.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bytes)
                    .build()
            } catch (e: SecurityException) {
                Log.w(TAG, "microphone not allowed: ${e.message}")
                return null
            } catch (e: UnsupportedOperationException) {
                Log.w(TAG, "microphone not available: ${e.message}")
                return null
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                Log.w(TAG, "microphone did not initialise")
                return null
            }
            return MicCapture(AudioRecorder(record), spotter, onHit, onStopped).also { it.begin() }
        }
    }
}

private class AudioRecorder(private val record: AudioRecord) : MicCapture.Recorder {
    override fun start() = record.startRecording()
    override fun read(frame: FloatArray): Int = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
    override fun stop() = record.stop()
    override fun release() = record.release()
}
