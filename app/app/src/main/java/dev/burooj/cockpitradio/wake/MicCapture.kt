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
internal class MicCapture private constructor(
    private val record: AudioRecord,
    private val spotter: WakeSpotter,
    private val onHit: (WakeTarget) -> Unit,
) : WakeCapture {
    @Volatile private var running = true
    private val thread = Thread(::loop, "radio-wake").apply { isDaemon = true }

    private fun loop() {
        val frame = FloatArray(AudioInput.FRAME)
        record.startRecording()
        while (running) {
            val n = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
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
            heard.firstOrNull()?.let(onHit)
        }
    }

    override fun close() {
        running = false
        runCatching { record.stop() }
        if (Thread.currentThread() != thread) runCatching { thread.join(1_000) }
        record.release()
        runCatching { spotter.reset() }
    }

    companion object {
        private const val TAG = "RadioWake"

        /** The open capture, listening; null when Android refuses the microphone (no permission, or another app has it). */
        fun open(spotter: WakeSpotter, onHit: (WakeTarget) -> Unit): MicCapture? {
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
            return MicCapture(record, spotter, onHit).also { it.thread.start() }
        }
    }
}
