package dev.burooj.cockpitradio.cues

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import dev.burooj.cockpitradio.call.Cue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/** A mute and a first frame share this lock, even before the call queue processes the switch. */
internal class CuePermit {
    @Volatile var revoked = false
        private set
    @Synchronized fun revoke() { revoked = true }
}

/**
 * Plays Hermes's cues through the call's audio path (T-219): the same media usage and routing as
 * the bots' spoken replies, so a cue follows Burooj to a headset or the car.
 *
 * Latency is the point. The clips sit in memory already at the device's own output rate (so the
 * mixer's fast path takes them, with no resampling at play time), the track is low-latency, and one
 * worker waits for requests, so a cue starts on the same thread hop as the event that asked for it.
 * Each cue logs one `cue_played` line with [System.nanoTime] stamps: when the event was received,
 * when the first frame was written to the track, and when the audio system reports that frame
 * presented. Those lines are what the timing proof reads.
 *
 * Cues play one after another; [stop] cuts the one playing and drops those waiting.
 *
 * @param busyElsewhere true while something else holds the call's audio focus (a spoken reply), in
 *   which case a cue doesn't ask for focus itself: a second request from this app would take the
 *   reply's focus away.
 */
class CuePlayer(
    private val audio: AudioManager,
    private val busyElsewhere: () -> Boolean,
    private val trackFactory: ((Clip) -> AudioTrack)? = null,
) {
    /** Cues whose first frame was written to a track (a test reads it). */
    internal val started = AtomicInteger(0)

    /**
     * Told, with the cue's label, when it starts to sound (true, once its first frame is written) and when it stops (false,
     * whatever ends it: the end of the clip, [stop], a failure). The call engine uses it to know the
     * microphone may be hearing a cue. Set once, before the first cue. The start callback queues
     * the event before play under the stop lock. It must never wait for the call to handle it.
     */
    @Volatile var onSounding: ((sounding: Boolean, label: String) -> Unit)? = null

    /** A test's hook: runs on the worker once it has taken a request, before it starts to play it. */
    @Volatile internal var afterTake: (() -> Unit)? = null
    /** A test can let Talk stop an already built track just before playback. */
    @Volatile internal var beforePlayback: (() -> Unit)? = null

    /** The live voice holds this app's focus for its reply. As with [busyElsewhere], a cue must not take it. */
    @Volatile internal var liveHasFocus = false

    /** Nothing plays while held: another app has the audio (a phone call, an interruption). See [hold]. */
    @Volatile private var held = false

    private class Request(val key: String, val label: String, val eventNs: Long, val generation: Int,
        val permit: CuePermit, val waitForQuiet: Boolean, val stillNeeded: () -> Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Channel<Request>(capacity = QUEUE_SIZE)
    // Give the worker back to other cues while the caller has the floor. These
    // requests retain their original mute permits and stop generations.
    private val parked = ArrayDeque<Request>()
    private var quiet = true
    private var pendingStarts = 0
    private val outputRate = audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48_000
    private val pending = AtomicInteger(0)

    // Independent of the speech engine and its cache, including before the first render.
    private val warning = CueCatalog.key(Cue.DeliveryUncertain) to deliveryWarning(outputRate)
    @Volatile private var clips: Map<String, Clip> = mapOf(warning)
    private var track: AudioTrack? = null // Under the same monitor as stop and the first write.
    @Volatile private var generation = 0
    @Volatile private var lastCueEndNs = 0L

    init {
        scope.launch {
            for (request in requests) {
                try {
                    releaseParked()
                    afterTake?.invoke()
                    playNow(request)
                } catch (e: Exception) {
                    Log.w(TAG, "cue ${request.label} failed: ${e.message}")
                } finally {
                    pending.decrementAndGet()
                }
            }
        }
    }

    /** The clips that can play, by [CueCatalog] key. Resampled once, here, off the playing path. */
    fun setClips(clips: Map<String, Clip>) {
        this.clips = clips.mapValues { it.value.resampled(outputRate) } + warning
    }

    fun has(key: String): Boolean = key in clips

    /**
     * Play the cue [key] as soon as the worker is free. [eventNs] is [System.nanoTime] when the event
     * behind it was received; [label] names it in the log. A cue not rendered yet is skipped, never
     * synthesized now.
     */
    fun play(key: String, label: String, eventNs: Long) = play(key, label, eventNs, CuePermit())

    @Synchronized internal fun play(
        key: String, label: String, eventNs: Long, permit: CuePermit,
        waitForQuiet: Boolean = false, stillNeeded: () -> Boolean = { true },
    ) {
        if (!stillNeeded()) return
        if (held) {
            Log.i(TAG, "cue_skipped label=$label reason=held")
            return
        }
        if (key !in clips) {
            Log.i(TAG, "cue_skipped label=$label reason=not_rendered")
            return
        }
        // Keep the existing limit of one in playback plus the bounded queue.
        if (pending.get() + parked.size <= QUEUE_SIZE) {
            enqueue(Request(key, label, eventNs, generation, permit, waitForQuiet || key == warning.first, stillNeeded))
        }
    }

    private fun enqueue(request: Request): Boolean {
        pending.incrementAndGet()
        if (requests.trySend(request).isSuccess) return true
        pending.decrementAndGet()
        return false
    }

    // Close immediately, before the serial call queue processes SpeechStarted.
    // An older event already on that queue must not undo a newer speech start.
    @Synchronized internal fun speechStarted() {
        pendingStarts++
        quiet = false
    }

    @Synchronized internal fun deliveryWindow(open: Boolean, handledStart: Boolean) {
        if (handledStart && pendingStarts > 0) pendingStarts--
        quiet = open && pendingStarts == 0
        releaseParked()
    }

    @Synchronized private fun releaseParked() {
        while (quiet && parked.isNotEmpty() && enqueue(parked.first())) parked.removeFirst()
    }

    /**
     * An interruption (a phone call, another app's audio): cut the cue that is playing and play no
     * more, so a cue is never laid over someone else's audio, until [release]. Cues that fall due
     * meanwhile are dropped, not saved up.
     */
    @Synchronized fun hold() {
        held = true
        stop()
    }

    /** The call has the audio again (the gate opened): cues play. */
    @Synchronized fun release() {
        held = false
    }

    /** Cut the cue that is playing and drop those waiting. */
    @Synchronized fun stop() {
        generation++
        parked.clear()
        while (requests.tryReceive().isSuccess) pending.decrementAndGet()
        runCatching { track?.pause(); track?.flush() }
    }

    /** Wait up to [timeoutMs] for the cues playing or waiting to end. Blocks the calling thread. */
    fun awaitIdle(timeoutMs: Long) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (pending.get() > 0 && System.nanoTime() < until) Thread.sleep(10)
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private suspend fun playNow(request: Request) {
        val clip = clips[request.key] ?: return
        // The generation it was asked for under, not the one now: a stop or hold that landed after the
        // worker took the request has to cancel it, and reading it here would miss that.
        val mine = request.generation
        if (generation != mine || held || request.permit.revoked) return
        val startNs = System.nanoTime()
        var focus: AudioFocusRequest? = null
        var t: AudioTrack? = null
        var sounding = false
        // Everything taken from here on is given back in the finally, whatever fails or stops us.
        try {
            focus = if (busyElsewhere() || liveHasFocus) null else requestFocus()
            val focusNs = System.nanoTime()
            if (generation != mine) return
            t = (trackFactory ?: ::newTrack)(clip)
            val builtNs = System.nanoTime()
            beforePlayback?.invoke()
            val playNs: Long
            val writtenNs: Long
            val written: Int
            // Talk stops us before opening the microphone. Either it wins and nothing plays,
            // or it flushes this write. Prime the silent track, then queue the echo window
            // before play: no captured sample can get ahead of that event on the call queue.
            synchronized(request.permit) {
                synchronized(this) {
                    if (generation != mine || held || request.permit.revoked || !request.stillNeeded()) return
                    if (request.waitForQuiet && !quiet) {
                        parked.addLast(request)
                        return
                    }
                    track = t
                    // The entire clip fits the new track's buffer.
                    written = t.write(clip.samples, 0, clip.samples.size, AudioTrack.WRITE_NON_BLOCKING)
                    writtenNs = System.nanoTime()
                    if (written != clip.samples.size) {
                        Log.w(TAG, "cue_skipped label=${request.label} reason=short_write frames=$written")
                        return
                    }
                    sounding = true
                    onSounding?.invoke(true, request.label)
                    if (generation != mine || held || request.permit.revoked) return
                    t.play()
                    playNs = System.nanoTime()
                    started.incrementAndGet()
                }
            }
            Log.i(
                TAG,
                "cue_played label=${request.label} event_ns=${request.eventNs} first_frame_written_ns=$writtenNs " +
                    "event_to_first_frame_ms=${ms(writtenNs - request.eventNs)} " +
                    "worker_wait_ms=${ms(startNs - request.eventNs)} focus_ms=${ms(focusNs - startNs)} " +
                    "track_build_ms=${ms(builtNs - focusNs)} play_ms=${ms(playNs - writtenNs)} write_ms=${ms(writtenNs - builtNs)} " +
                    "frames=$written clip_ms=${clip.durationMs} focus=${focus != null} " +
                    "since_last_cue_ms=${if (lastCueEndNs == 0L) -1 else ms(startNs - lastCueEndNs)} " +
                    "perf_mode=${t.performanceMode} buffer_frames=${t.bufferSizeInFrames} rate=${clip.sampleRate}",
            )
            if (generation != mine) return
            presented(t, request, clip.sampleRate, mine)
            // Let the clip play out: until every frame has been played, a stop, or twice its length.
            val deadline = System.nanoTime() + (clip.durationMs * 2 + 300) * 1_000_000
            while (generation == mine && t.playState == AudioTrack.PLAYSTATE_PLAYING &&
                t.playbackHeadPosition < written && System.nanoTime() < deadline
            ) {
                delay(15)
            }
        } finally {
            lastCueEndNs = System.nanoTime()
            t?.let {
                synchronized(this) {
                    runCatching { it.pause(); it.flush() }
                    if (track === it) track = null
                }
                it.release()
            }
            focus?.let { audio.abandonAudioFocusRequest(it) }
            // Last, so "stopped" is only said once the audio really has been.
            if (sounding) runCatching { onSounding?.invoke(false, request.label) }
        }
    }

    /** When the audio system says the first frame was presented, relative to the event. */
    private suspend fun presented(t: AudioTrack, request: Request, rate: Int, mine: Int) {
        val ts = AudioTimestamp()
        repeat(40) {
            if (generation != mine) return
            if (t.getTimestamp(ts) && ts.framePosition > 0) {
                // Walk the reported position back to frame 0: the moment the first frame was presented.
                val firstFrameNs = ts.nanoTime - ts.framePosition * 1_000_000_000L / rate
                Log.i(
                    TAG,
                    "cue_presented label=${request.label} presented_ns=$firstFrameNs " +
                        "event_to_presented_ms=${ms(firstFrameNs - request.eventNs)}",
                )
                return
            }
            delay(5)
        }
        Log.i(TAG, "cue_presented label=${request.label} presented_ns=unavailable")
    }

    private fun newTrack(clip: Clip): AudioTrack {
        val bytes = clip.samples.size * 2
        return AudioTrack.Builder()
            .setAudioAttributes(ATTRIBUTES)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(clip.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(bytes, AudioTrack.getMinBufferSize(clip.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
            .build()
    }

    /** Transient focus that lets other audio (the car's music) duck under the cue. Null when refused or not asked for. */
    private fun requestFocus(): AudioFocusRequest? {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(ATTRIBUTES)
            .build()
        return if (audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) request else null
    }

    private fun ms(ns: Long) = "%.1f".format(ns / 1_000_000.0)

    private companion object {
        const val QUEUE_SIZE = 8
        const val TAG = "RadioCue"

        // The same usage as spoken replies (VoiceFront), so cues route and ride the volume the same way.
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

/** Two falling notes with a short gap. Fade the edges to avoid a click on either side. */
private fun deliveryWarning(rate: Int): Clip {
    fun frames(ms: Int) = rate * ms / 1_000
    // Leave just over one hands-free end-of-speech pause before the serial player can
    // start a spoken cue. A detection from the notes should finish before new words begin.
    val samples = ShortArray(frames(345 + 360))
    fun note(startMs: Int, endMs: Int, hz: Int) {
        val start = frames(startMs)
        val length = frames(endMs) - start
        val fade = frames(10).coerceAtLeast(1)
        for (i in 0 until length) {
            val gain = minOf(i, length - i - 1, fade).toDouble() / fade
            samples[start + i] = (5_800 * gain * sin(2 * PI * hz * i / rate)).toInt().toShort()
        }
    }
    note(0, 125, 660)
    note(180, 345, 440)
    return Clip(rate, samples)
}
