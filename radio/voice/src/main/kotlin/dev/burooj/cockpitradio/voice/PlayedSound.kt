package dev.burooj.cockpitradio.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * The last few seconds Radio sent to the speaker, at the microphone's rate, and when each sample came out. With it,
 * [EchoCanceller] can take Radio's own voice out of what the microphone hears.
 *
 * One microphone reader reads. A reply and a short sound may each write, but only the one that started last counts.
 */
class PlayedSound {
    /** Where a speaker track is: this frame of it was heard at this moment. */
    data class Heard(
        val frame: Long,
        val atNanos: Long,
    )

    /** Goes up when a sound starts, and its place in time is worked out anew: [EchoCanceller.realign]. */
    @Volatile
    var starts = 0
        private set

    /** Which speaker, headset or car Radio came out of last, or null until Android has said. */
    @Volatile
    var speaker: Int? = null
        private set

    /** How loud the phone's volume makes it, so changing the volume doesn't undo what [EchoCanceller] learned. */
    @Volatile
    var phoneVolume: () -> Float = { 1f }
    private var phoneGain = 1f
    private var reads = 0

    private val ring = FloatArray(RING)
    private var written = 0L
    private var trackRate = 0
    private var resampler: Resampler? = null
    private var position: (() -> Heard?)? = null
    private var owner: Any? = null
    private var findSpeaker: () -> Int? = { null }
    private var speakerDue = true

    /** From which sample of [written] on each volume counts. */
    private val gains = ArrayDeque<Pair<Long, Float>>()

    /** Sample index the next [read] starts at, once locked to the speaker's clock. */
    private var cursor = -1L

    /** Starts a new speaker track at [rate]. [position] says where its playback is, and [speaker] what it comes out of. */
    @Synchronized
    fun startTrack(
        owner: Any,
        rate: Int,
        volume: Float,
        speaker: () -> Int? = { null },
        position: () -> Heard?,
    ) {
        findSpeaker = speaker
        this.owner = owner
        trackRate = rate
        resampler = Resampler(rate, MicCapture.SAMPLE_RATE)
        written = 0
        cursor = -1
        reads = 0
        this.position = position
        gains.clear()
        gains.addLast(0L to volume)
    }

    /** False once another track started, or this one ended: [read] then knows nothing of it. */
    @Synchronized
    fun ownedBy(owner: Any): Boolean = owner === this.owner

    /** Sound handed to the speaker track, in order. */
    @Synchronized
    fun append(
        owner: Any,
        samples: ShortArray,
        offset: Int,
        count: Int,
    ) {
        if (owner !== this.owner) return
        val out = resampler?.push(samples, offset, count) ?: return
        for (v in out) ring[(written++ % RING).toInt()] = v
    }

    /**
     * The track plays at [volume] from [frame] on: the next one the speaker takes. What it took already comes out as loud
     * as before, for about a sixth of a second on the S10. Taking that for quiet made Radio hear a stranger in itself.
     */
    @Synchronized
    fun volume(
        owner: Any,
        volume: Float,
        frame: Long,
    ) {
        if (owner !== this.owner) return
        gains.addLast(frame * MicCapture.SAMPLE_RATE / trackRate to volume)
        while (gains.size > MAX_GAINS) gains.removeFirst()
    }

    /** The track is gone, so what was queued never came out. */
    @Synchronized
    fun endTrack(owner: Any) {
        if (owner !== this.owner) return
        this.owner = null
        position = null
        resampler = null
        cursor = -1
    }

    /**
     * Fills [out] with what the speaker played while a microphone frame that began at [atNanos] was recorded, starting
     * [LEAD] samples early, so the sound always comes before its echo.
     *
     * The speaker and microphone run off one clock, so once locked it moves on sample by sample: following each
     * timestamp instead would shift by a sample or two every frame, and nothing could be cancelled.
     *
     * @return false when nothing was playing; [out] is then silent.
     */
    @Synchronized
    fun read(
        atNanos: Long,
        out: FloatArray,
    ): Boolean {
        out.fill(0f)
        val heard = position?.invoke()
        if (heard == null || trackRate == 0) {
            cursor = -1
            return false
        }
        if (reads++ % CHECK_READS == 0) {
            phoneGain = phoneVolume()
            speakerDue = true
        }
        if (speakerDue) {
            findSpeaker()?.let {
                speaker = it
                speakerDue = false
            }
        }
        if (heard.frame <= 0) {
            // Nothing has come out yet, and until then Android's time for it is a guess that changes at every question.
            cursor = -1
            return false
        }
        val seconds = heard.frame.toDouble() / trackRate + (atNanos - heard.atNanos) / 1e9
        val due = (seconds * MicCapture.SAMPLE_RATE).roundToLong() + LEAD
        if (cursor < 0 || kotlin.math.abs(due - cursor) > RELOCK) {
            cursor = due
            starts++
        }
        var any = false
        for (i in out.indices) {
            val at = cursor + i
            if (at < 0 || at >= written || at < written - RING) continue
            val v = ring[(at % RING).toInt()] * phoneGain * (gains.lastOrNull { it.first <= at } ?: gains.first()).second
            out[i] = v
            if (v != 0f) any = true
        }
        cursor += out.size
        return any
    }

    companion object {
        private const val RING = MicCapture.SAMPLE_RATE * 8
        private const val MAX_GAINS = 32

        /** About half a second. */
        private const val CHECK_READS = 16

        /** 10 ms: covers the error in Android's timestamps. */
        const val LEAD = 160

        /** Past 8 ms apart, playback paused or restarted: lock again. */
        private const val RELOCK = 128L
    }
}

/** Converts a stream of 16-bit sound from one sample rate to another, without clicks between pieces. */
internal class Resampler(
    private val from: Int,
    private val to: Int,
) {
    private val step = from.toDouble() / to
    private val cutoff = minOf(1.0, to.toDouble() / from) * 0.95
    private val half = kotlin.math.ceil(ZEROS / cutoff).toInt()
    private var tail = FloatArray(half) // sound before the first piece is silence
    private var next = half.toDouble() // where the next output sample falls, counted from the start of tail

    fun push(
        samples: ShortArray,
        offset: Int = 0,
        count: Int = samples.size,
    ): FloatArray {
        val x = FloatArray(tail.size + count)
        tail.copyInto(x)
        for (i in 0 until count) x[tail.size + i] = samples[offset + i] / 32768f
        if (from == to) {
            tail = FloatArray(0)
            return x.copyOfRange(x.size - count, x.size)
        }
        val out = ArrayList<Float>((count / step).toInt() + 2)
        while (next + half < x.size) {
            val base = next.toInt()
            val frac = next - base
            var sum = 0.0
            for (k in -half + 1..half) {
                val t = k - frac
                sum += x[base + k] * kernel(t)
            }
            out += sum.toFloat()
            next += step
        }
        val keepFrom = (next.toInt() - half).coerceIn(0, x.size)
        tail = x.copyOfRange(keepFrom, x.size)
        next -= keepFrom
        return out.toFloatArray()
    }

    private fun kernel(t: Double): Double {
        if (kotlin.math.abs(t) >= half) return 0.0
        val window = 0.5 + 0.5 * cos(PI * t / half)
        val x = PI * t * cutoff
        val sinc = if (kotlin.math.abs(x) < 1e-9) 1.0 else sin(x) / x
        return cutoff * sinc * window
    }

    private companion object {
        const val ZEROS = 8
    }
}
