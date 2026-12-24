package dev.burooj.cockpitradio.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import dev.burooj.cockpitradio.contract.Failure
import kotlinx.coroutines.delay
import kotlin.concurrent.thread

/** The parts of [AudioTrack] that [ReplyPlayer] uses, so it can be tested without a phone. */
interface PcmTrack {
    /** Frames that have come out so far. */
    val head: Long

    /** Which frame was heard when, or null until Android knows. */
    fun heard(): PlayedSound.Heard?

    /** The speaker, headset or car it comes out of, or null until Android knows. */
    val speaker: Int? get() = null

    fun setVolume(volume: Float)

    /** Waits for room. Returns the samples taken, or a negative error. */
    fun write(
        samples: ShortArray,
        offset: Int,
        count: Int,
    ): Int

    /** Silence now, and free the speaker. */
    fun close()
}

/**
 * Plays one reply after another through a single speaker track, so pieces follow each other without a gap, the volume
 * changes at once in the middle of a word, and [played] always knows what the speaker is saying.
 *
 * Sound goes in faster than it comes out. Nothing is written to disk.
 */
class ReplyPlayer(
    private val openTrack: (sampleRate: Int) -> PcmTrack,
    private val played: PlayedSound = PlayedSound(),
    private val nanos: () -> Long = System::nanoTime,
    private val onDone: (Stats) -> Unit = {},
) {
    /** @property longestGapMs the longest silence because sound was still missing, while a reply was under way. */
    data class Stats(
        val playedMs: Long,
        val longestGapMs: Long,
    )

    private class Piece(
        val samples: ShortArray,
        val rate: Int,
    )

    private class Mark(
        val frame: Long,
        val action: () -> Unit,
    )

    private val lock = Object()
    private val pieces = ArrayDeque<Piece>()
    private val marks = ArrayDeque<Mark>()
    private var writer: Thread? = null
    private var generation = 0
    private var track: PcmTrack? = null
    private var trackRate = 0
    private var trackStart = 0L
    private var volume = RadioVoiceOut.FULL_VOLUME
    private var queued = 0L
    private var written = 0L
    private var finishing = false
    private var failure: Failure? = null
    private var dryAt = 0L
    private var longestGap = 0L

    /** The frame the next piece will start at, for [mark]. */
    val end: Long get() = synchronized(lock) { queued }

    /** Adds sound to the end. Returns at once. */
    fun play(
        samples: ShortArray,
        rate: Int,
    ) {
        if (samples.isEmpty()) return
        synchronized(lock) {
            finishing = false
            pieces.addLast(Piece(samples, rate))
            queued += samples.size
            if (writer == null) startWriter()
            lock.notifyAll()
        }
    }

    /** Runs [action] once the speaker has reached [frame]. Dropped by [stop]. */
    fun mark(
        frame: Long,
        action: () -> Unit,
    ) {
        synchronized(lock) {
            val at = marks.indexOfFirst { it.frame > frame }
            if (at < 0) marks.addLast(Mark(frame, action)) else marks.add(at, Mark(frame, action))
        }
    }

    /** Milliseconds of sound not heard yet. */
    fun waitingMs(): Long =
        synchronized(lock) {
            val rate = trackRate.takeIf { it > 0 } ?: pieces.firstOrNull()?.rate ?: return 0
            (queued - head()).coerceAtLeast(0) * 1_000 / rate
        }

    /** Nothing more is coming: the speaker is freed once everything has been heard. */
    fun finish(): Unit =
        synchronized(lock) {
            finishing = true
            lock.notifyAll()
        }

    /** Waits until everything has been heard, and the speaker is free. */
    suspend fun drain(): Failure? {
        val mine =
            synchronized(lock) {
                if (writer == null) return failure.also { failure = null }
                finish()
                generation
            }
        while (synchronized(lock) { generation == mine && writer != null }) delay(POLL_MS)
        return synchronized(lock) { failure.also { failure = null } }
    }

    /** Takes effect on the sound already playing. */
    fun setVolume(volume: Float) {
        synchronized(lock) {
            this.volume = volume
            track?.let {
                it.setVolume(volume)
                played.volume(this, volume, nanos())
            }
        }
    }

    /** Silence now, and forget what was waiting. */
    fun stop() {
        synchronized(lock) {
            generation++
            writer = null
            reset()
            lock.notifyAll()
        }
    }

    private fun startWriter() {
        val mine = generation
        writer = thread(name = "radio-reply", isDaemon = true, priority = Thread.MAX_PRIORITY) { run(mine) }
    }

    private fun run(mine: Int) {
        var piece: Piece? = null
        var at = 0
        while (true) {
            fireMarks(mine)
            var sink: PcmTrack? = null
            synchronized(lock) {
                if (generation != mine) return
                if (piece == null) {
                    piece = pieces.removeFirstOrNull()
                    at = 0
                }
                val rate = piece?.rate
                when {
                    rate == null -> if (overOrDry()) return

                    // A new rate needs a new track, and so does a reply whose place in [played] a short sound took, or
                    // the rest of it couldn't be taken out of the microphone. The old one plays out first.
                    track != null && (trackRate != rate || !played.ownedBy(this)) -> if (head() >= written) closeTrack()

                    else -> {
                        noteSound()
                        sink = track ?: open(rate) ?: return
                    }
                }
                if (sink == null) lock.wait(POLL_MS)
            }
            val speaker = sink ?: continue
            val current = piece ?: continue
            val count = minOf(current.rate / SLICES_PER_S, current.samples.size - at)
            val took = runCatching { speaker.write(current.samples, at, count) }.getOrDefault(-1)
            synchronized(lock) {
                if (generation != mine) return
                if (took < 0) {
                    fail("Audio output failed (error $took).")
                    return
                }
                played.append(this, current.samples, at, took)
                written += took
            }
            at += took
            if (at >= current.samples.size) piece = null
        }
    }

    // Everything from here to fireMarks runs with the lock held.

    private fun head(): Long = track?.let { trackStart + it.head } ?: written

    private fun open(rate: Int): PcmTrack? =
        try {
            openTrack(rate).also {
                it.setVolume(volume)
                track = it
                trackRate = rate
                trackStart = written
                played.startTrack(this, rate, volume, nanos(), it::speaker, it::heard)
            }
        } catch (e: Exception) {
            fail("Audio output unavailable: ${e.message ?: e.javaClass.simpleName}")
            null
        }

    /** Nothing is waiting to be written. True once the reply is over. */
    private fun overOrDry(): Boolean {
        if (head() < written) return false
        if (finishing && marks.isEmpty()) {
            onDone(Stats(playedMs = if (trackRate > 0) written * 1_000 / trackRate else 0, longestGapMs = longestGap / 1_000_000))
            writer = null
            reset()
            return true
        }
        if (dryAt == 0L) dryAt = nanos()
        return false
    }

    private fun noteSound() {
        if (dryAt == 0L) return
        longestGap = maxOf(longestGap, nanos() - dryAt)
        dryAt = 0L
    }

    private fun fail(message: String) {
        failure = Failure(Failure.Kind.OTHER, message)
        writer = null
        reset()
    }

    private fun closeTrack() {
        track?.close()
        track = null
        played.endTrack(this)
    }

    private fun reset() {
        closeTrack()
        pieces.clear()
        marks.clear()
        trackRate = 0
        trackStart = 0
        queued = 0
        written = 0
        finishing = false
        dryAt = 0
        longestGap = 0
    }

    /** Runs what is due, without the lock, since it may call back into a reply's own lock. */
    private fun fireMarks(mine: Int) {
        while (true) {
            val action =
                synchronized(lock) {
                    if (generation != mine) return
                    val next = marks.firstOrNull() ?: return
                    val allHeard = finishing && written == queued && head() >= written
                    if (next.frame > head() && !allHeard) return
                    // Nothing has come out yet, so even a mark at the very start waits.
                    if (track == null && written < queued) return
                    marks.removeFirst().action
                }
            action()
        }
    }

    companion object {
        private const val POLL_MS = 10L

        /** 20 ms at a time, so marks and [stop] are never far behind. */
        private const val SLICES_PER_S = 50

        fun speaker(attributes: AudioAttributes): (Int) -> PcmTrack = { rate -> SpeakerTrack(rate, attributes) }
    }
}

private class SpeakerTrack(
    rate: Int,
    attributes: AudioAttributes,
) : PcmTrack {
    private val track: AudioTrack
    private val stamp = AudioTimestamp()

    init {
        val format =
            AudioFormat
                .Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        val least = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track =
            AudioTrack
                .Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(least, rate)) // half a second
                .build()
        // By default nothing plays until the whole buffer is full, so a short reply would never start.
        track.setStartThresholdInFrames(1)
        track.play()
    }

    override val head: Long get() = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL

    override fun heard(): PlayedSound.Heard? =
        synchronized(stamp) {
            if (runCatching { track.getTimestamp(stamp) }.getOrDefault(false)) PlayedSound.Heard(stamp.framePosition, stamp.nanoTime) else null
        }

    override val speaker: Int? get() = runCatching { track.routedDevice?.id }.getOrNull()

    override fun setVolume(volume: Float) {
        track.setVolume(volume)
    }

    override fun write(
        samples: ShortArray,
        offset: Int,
        count: Int,
    ): Int = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)

    override fun close() {
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
