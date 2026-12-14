package dev.burooj.cockpitradio.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Plays silence on [attributes]' stream from construction until [close] (T-231).
 *
 * On the S23+, while the phone is locked, Samsung keeps a call's process on the three little CPU
 * cores (cpuset `moderate`) until it is playing audio, and moves it to the big cores (`foreground`)
 * within half a second once it is. A reply renders before it plays, so without this its first
 * sentence renders on the little cores: 6 to 10 s to first audio instead of about 1.6 s. Playing
 * silence from the moment the reply arrives moves the process first. Measured in
 * docs/research/2026-12-13-locked-speech-speed.md.
 *
 * Silence is written 20 ms at a time from its own thread, so the real reply's track can start the
 * moment its first audio is ready; nothing queued here delays it.
 *
 * Any thread may [close] it, more than once and at the same time: every caller returns with the
 * track stopped, without waiting for the writer (close sits on the reply's first-audio path), and
 * only the writer frees the track, once it is out of `write()`. If the writer is still stuck in
 * `write()` [RELEASE_BACKSTOP_MS] after a close (a pause that was swallowed just before a write
 * began leaves it waiting for room that a paused track never makes), the track is released from
 * outside, which is what wakes a blocked write; the writer then leaves on its own.
 */
class OutputPrimer internal constructor(
    attributes: AudioAttributes,
    /** How long after a close a writer still stuck in `write()` is left before the track is released from outside. */
    private val releaseBackstopMs: Long = RELEASE_BACKSTOP_MS,
    newTrack: (AudioAttributes) -> AudioTrack,
) : AutoCloseable {
    constructor(attributes: AudioAttributes) : this(attributes, newTrack = { silenceTrack(it) })

    // Guards running, play(), pause(), release() and the frame count, so close() never races the
    // writer on them and nothing is counted once close() has returned.
    private val lock = Any()
    @Volatile private var running = true
    private var released = false // guarded by lock
    private var backstop: ScheduledFuture<*>? = null // guarded by lock
    private val written = AtomicLong()

    /** Counted down when the writer thread has left, after the track was freed (by it or by the backstop). Tests wait on it. */
    internal val writerLeft = java.util.concurrent.CountDownLatch(1)

    /** Frames of silence written so far. */
    val framesWritten: Long get() = written.get()

    private val track: AudioTrack? = try {
        newTrack(attributes)
    } catch (e: Exception) {
        Log.w(TAG, "no primer track: ${e.message}")
        null
    }
    private val writer = track?.let { t ->
        Thread({
            // 20 ms of 16-bit silence, as bytes.
            val zeros = ByteArray(RATE / 50 * 2)
            try {
                // Not once closed: close() may have run before this thread got going.
                val started = synchronized(lock) { running.also { if (it) t.play() } }
                while (started && running) {
                    // close() pauses the track, which makes a blocking write return. A track that
                    // takes nothing (paused, its output gone) ends the primer rather than spin: it
                    // only ever helps, and the reply's own track still plays.
                    val n = t.write(zeros, 0, zeros.size)
                    if (n <= 0) break
                    val more = synchronized(lock) { running.also { if (it) written.addAndGet(n / 2L) } }
                    if (!more) break
                }
            } catch (e: Exception) {
                Log.w(TAG, "primer stopped: ${e.message}")
            } finally {
                // Freed here, once this thread is out of write() (or by the backstop, if it never was).
                synchronized(lock) {
                    running = false
                    backstop?.cancel(false)
                    release(t)
                }
                writerLeft.countDown()
            }
        }, "RadioPrimer").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Stop the silence now. A second caller waits for the first to have stopped the track; the
     * writer frees it when it next leaves `write()`, which pausing makes prompt.
     */
    override fun close() {
        synchronized(lock) {
            if (running) {
                running = false
                track?.let { t ->
                    runCatching { t.pause(); t.flush() }
                    backstop = REAPER.schedule({ synchronized(lock) { release(t) } }, releaseBackstopMs, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    /** Free [t] once, whichever of the writer and the backstop gets here first. Called under [lock]. */
    private fun release(t: AudioTrack) {
        if (released) return
        released = true
        runCatching { t.release() }
    }

    private companion object {
        const val TAG = "RadioVoiceFront"
        const val RATE = 24_000
        const val RELEASE_BACKSTOP_MS = 500L

        /** One idle daemon thread for every primer's backstop; a task waits here for half a second at most. */
        val REAPER = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "RadioPrimerReaper").apply { isDaemon = true } }

        fun silenceTrack(attributes: AudioAttributes): AudioTrack = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT))
            .build()
    }
}
