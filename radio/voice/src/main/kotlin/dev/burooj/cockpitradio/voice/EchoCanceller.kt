package dev.burooj.cockpitradio.voice

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Takes Radio's own voice out of what the microphone hears, and says when somebody is talking over it.
 *
 * On the S10 Radio's voice reaches the microphone about 25 dB louder than a person a metre away, so loudness can't tell
 * them apart. But Radio knows what it played ([PlayedSound]). This learns how the speaker and room change that sound,
 * and subtracts the result, which leaves about a hundredth of it. Android's own canceller removes the person too.
 *
 * Two filters run together: one always learning, and one doing the subtracting, which takes over what the first has
 * learned only when that works better. Someone talking confuses the first and never reaches the second.
 *
 * Not thread-safe: the microphone reader owns it.
 */
class EchoCanceller {
    private val learning = Filter()
    private val working = Filter()
    private val refRe = Array(PARTS) { FloatArray(BINS) }
    private val refIm = Array(PARTS) { FloatArray(BINS) }
    private var newest = 0
    private val lastRef = FloatArray(BLOCK)
    private var learningError = 1e-9f
    private var workingError = 1e-9f
    private val detector = Detector()

    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)
    private val echo = FloatArray(BLOCK)
    private val learningOut = FloatArray(BLOCK)
    private val power = FloatArray(BINS)
    private val errorRe = FloatArray(BINS)
    private val errorIm = FloatArray(BINS)

    /**
     * How much more sound there is than Radio's own voice explains: under 0 is nothing, a voice at speaking distance
     * gives 1 to 3. Steady background noise is learned and doesn't count.
     */
    var talkOver = -1f
        private set

    /** Blocks of Radio's voice still to hear before its own first second can't be taken for somebody else. */
    private var toLearn = LEARN_BLOCKS

    /** It has heard enough of Radio to know this speaker and room, now or in an earlier run. */
    val learned: Boolean get() = toLearn == 0

    /** How much of the time Radio's voice was fully explained lately, from 0 to 1. */
    private var explained = 0f
    private var blocksOfRadio = 0

    // How far off the start of this sound is: see [realign].
    private var knowsPath = false
    private var looks = LOOK_BLOCKS.size
    private var looked = 0
    private var waited = 0
    private var misses = 0
    private val crossRe = FloatArray(BLOCK)
    private val crossIm = FloatArray(BLOCK)
    private var echoSum = 0f
    private var micSum = 0f

    /**
     * Radio's own voice is being taken out, or doesn't reach the microphone, so what is left is somebody else. False
     * where the echo comes too late or changes too much, as it may in a car: a voice there can be Radio's own.
     */
    val trusted: Boolean get() = blocksOfRadio >= LEARN_BLOCKS && explained > TRUSTED

    /**
     * Cleans one [BLOCK] of microphone sound in place. [played] is what the speaker played meanwhile, and [talking]
     * whether that is Radio's voice: its short sounds are over before a late echo of them arrives, so they prove nothing.
     */
    fun clean(
        mic: FloatArray,
        played: FloatArray,
        talking: Boolean,
    ) {
        require(mic.size == BLOCK && played.size == BLOCK)
        push(played)
        val cleaned = FloatArray(BLOCK)
        for (k in 0 until BINS) {
            var p = 0f
            for (i in 0 until PARTS) p += refRe[i][k] * refRe[i][k] + refIm[i][k] * refIm[i][k]
            power[k] = p
        }
        val mean = power.average().toFloat()
        val radioSpeaks = mean * BINS > SILENCE
        subtract(working, mic, cleaned)
        if (radioSpeaks && talking && lookForShift(mic)) subtract(working, mic, cleaned)
        val aligned = looks > 0
        subtract(learning, mic, learningOut, keepEcho = false)
        if (radioSpeaks && aligned) learn(mean)

        learningError = 0.7f * learningError + 0.3f * energy(learningOut)
        workingError = 0.7f * workingError + 0.3f * energy(cleaned)
        if (!aligned) {
            // Neither can be judged yet.
            learning.copyFrom(working)
            learningError = workingError
        } else if (learningError < 0.7f * workingError) {
            working.copyFrom(learning)
            knowsPath = true
            workingError = learningError
        } else if (learningError > 1.5f * workingError) {
            learning.copyFrom(working)
            learningError = workingError
        }
        talkOver = detector.next(cleaned, echo)
        if (!aligned) talkOver = minOf(talkOver, 0f)
        if (radioSpeaks && aligned) {
            if (talking) explained += max(EXPLAINED_RATE, 1f / ++blocksOfRadio) * ((if (talkOver < 0.5f) 1f else 0f) - explained)
            if (toLearn > 0) {
                // What is left of Radio's first second is Radio, not somebody talking over it.
                talkOver = minOf(talkOver, 0f)
                if (talking) toLearn--
            }
        }
        cleaned.copyInto(mic)
    }

    /** Call when the microphone has just opened: what played before then left no echo in it. */
    fun restart() {
        for (i in 0 until PARTS) {
            refRe[i].fill(0f)
            refIm[i].fill(0f)
        }
        lastRef.fill(0f)
        talkOver = -1f
        realign()
        // Radio may come out of something else than last time.
        newSpeaker()
    }

    /** Radio now comes out of something else, so how well it knew that echo says nothing: [trusted] is earned again. */
    fun newSpeaker() {
        explained = 0f
        blocksOfRadio = 0
    }

    /** What it has learned about this phone's speaker, to start from next time. Holds no sound. */
    fun save(): ByteArray {
        val out = ByteBuffer.allocate(SAVED_BYTES).putInt(VERSION)
        for (row in working.re + working.im) row.forEach(out::putFloat)
        detector.leak.forEach(out::putFloat)
        return out.array()
    }

    /** Starts from [saved]. Anything unusable is ignored. */
    fun load(saved: ByteArray) {
        if (saved.size != SAVED_BYTES) return
        val from = ByteBuffer.wrap(saved)
        if (from.getInt() != VERSION) return
        val values = FloatArray((SAVED_BYTES - 4) / 4) { from.getFloat() }
        if (values.any { !it.isFinite() } || values.take(values.size - detector.leak.size).all { it == 0f }) return
        var at = 0
        for (row in working.re + working.im) for (k in row.indices) row[k] = values[at++]
        for (k in detector.leak.indices) detector.leak[k] = values[at++].coerceIn(Detector.LEAST_LEAK, 1f)
        learning.copyFrom(working)
        toLearn = 0
        knowsPath = true
        realign()
    }

    /**
     * Radio's sound starts anew, a reply for example. Android says only within half a millisecond when it comes out, and
     * a tenth of that is already too much: what was learned from the last reply then removes nothing. So the first few
     * loud blocks show how far off it is this time ([lookForShift]).
     */
    fun realign() {
        looks = if (knowsPath) 0 else LOOK_BLOCKS.size
        startLook()
        waited = 0
        misses = 0
    }

    private fun startLook() {
        looked = 0
        crossRe.fill(0f)
        crossIm.fill(0f)
        echoSum = 0f
        micSum = 0f
    }

    /** Compares the echo it expects with what the microphone hears. True when it moved what it has learned to match. */
    private fun lookForShift(mic: FloatArray): Boolean {
        if (looks == LOOK_BLOCKS.size) return false
        val expected = energy(echo)
        if (expected < LOUD) {
            // No echo to go by, as with headphones: go on without.
            if (looks == 0 && ++waited == LEARN_BLOCKS) looks = LOOK_BLOCKS.size
            return false
        }
        // Both sounds are real, so one transform does for two.
        echo.copyInto(re)
        re.fill(0f, BLOCK)
        mic.copyInto(im)
        im.fill(0f, BLOCK)
        Fft.forward(re, im)
        for (k in 1 until BLOCK) {
            val er = (re[k] + re[SIZE - k]) / 2
            val ei = (im[k] - im[SIZE - k]) / 2
            val mr = (im[k] + im[SIZE - k]) / 2
            val mi = (re[SIZE - k] - re[k]) / 2
            crossRe[k] += er * mr + ei * mi
            crossIm[k] += er * mi - ei * mr
        }
        echoSum += expected
        micSum += energy(mic)
        if (++looked < LOOK_BLOCKS[looks]) return false

        var best = 0f
        var bestMatch = -1f
        for (step in -FURTHEST * STEPS..FURTHEST * STEPS) {
            val shift = step.toFloat() / STEPS
            val match = matchAt(shift)
            if (match > bestMatch) {
                bestMatch = match
                best = shift
            }
        }
        startLook()
        if (bestMatch < SAME_PATH) {
            // The speaker may still be waking up, which on the S10 takes up to a third of a second, so it looks again.
            // If that doesn't help, the phone was moved, or something covers the speaker: what it knew is of little use.
            if (looks == 0) {
                if (++misses < TRIES) return false
                toLearn = LEARN_BLOCKS
            }
            looks++
            return false
        }
        looks++
        if (best == 0f) return false
        working.shift(best)
        learning.copyFrom(working)
        learningError = workingError
        return true
    }

    /** From -1 to 1: how alike the expected echo, [shift] samples later, and the microphone's sound are. */
    private fun matchAt(shift: Float): Float {
        var sum = 0.0
        val turn = 2 * PI * shift / SIZE
        for (k in 1 until BLOCK) sum += crossRe[k] * cos(turn * k) - crossIm[k] * sin(turn * k)
        // Parseval: half the bins of a transform of SIZE hold half the energy.
        return (2 * sum / SIZE / sqrt(echoSum.toDouble() * micSum + 1e-20)).toFloat()
    }

    private fun Filter.shift(samples: Float) {
        val path = FloatArray(PARTS * BLOCK)
        for (i in 0 until PARTS) {
            this.re[i].copyInto(this@EchoCanceller.re)
            this.im[i].copyInto(this@EchoCanceller.im)
            toTime()
            this@EchoCanceller.re.copyInto(path, i * BLOCK, 0, BLOCK)
        }
        val whole = samples.roundToInt()
        val part = samples - whole
        val kernel =
            FloatArray(2 * KERNEL + 1) {
                val x = it - KERNEL - part
                val window = 0.5 + 0.5 * cos(PI * x / (KERNEL + 1))
                (if (kotlin.math.abs(x) < 1e-6) 1.0 else sin(PI * x) / (PI * x) * window).toFloat()
            }
        val moved =
            FloatArray(path.size) { n ->
                var sum = 0f
                for (j in kernel.indices) {
                    val from = n - whole - (j - KERNEL)
                    if (from in path.indices) sum += path[from] * kernel[j]
                }
                sum
            }
        for (i in 0 until PARTS) {
            val re = this@EchoCanceller.re
            val im = this@EchoCanceller.im
            re.fill(0f)
            im.fill(0f)
            moved.copyInto(re, 0, i * BLOCK, (i + 1) * BLOCK)
            Fft.forward(re, im)
            re.copyInto(this.re[i], 0, 0, BINS)
            im.copyInto(this.im[i], 0, 0, BINS)
        }
    }

    private fun push(played: FloatArray) {
        lastRef.copyInto(re)
        played.copyInto(re, BLOCK)
        im.fill(0f)
        Fft.forward(re, im)
        newest = (newest + PARTS - 1) % PARTS
        re.copyInto(refRe[newest], 0, 0, BINS)
        im.copyInto(refIm[newest], 0, 0, BINS)
        played.copyInto(lastRef)
    }

    private fun subtract(
        filter: Filter,
        mic: FloatArray,
        out: FloatArray,
        keepEcho: Boolean = true,
    ) {
        re.fill(0f)
        im.fill(0f)
        for (i in 0 until PARTS) {
            val xr = refRe[(newest + i) % PARTS]
            val xi = refIm[(newest + i) % PARTS]
            val fr = filter.re[i]
            val fi = filter.im[i]
            for (k in 0 until BINS) {
                re[k] += xr[k] * fr[k] - xi[k] * fi[k]
                im[k] += xr[k] * fi[k] + xi[k] * fr[k]
            }
        }
        toTime()
        for (i in 0 until BLOCK) {
            val e = re[BLOCK + i]
            if (keepEcho) echo[i] = e
            out[i] = mic[i] - e
        }
    }

    private fun learn(meanPower: Float) {
        re.fill(0f)
        im.fill(0f)
        learningOut.copyInto(re, BLOCK)
        Fft.forward(re, im)
        re.copyInto(errorRe, 0, 0, BINS)
        im.copyInto(errorIm, 0, 0, BINS)
        for (i in 0 until PARTS) {
            val xr = refRe[(newest + i) % PARTS]
            val xi = refIm[(newest + i) % PARTS]
            im.fill(0f)
            re.fill(0f)
            for (k in 0 until BINS) {
                val step = RATE / (power[k] + 1e-3f * meanPower + 1e-4f)
                re[k] = step * (xr[k] * errorRe[k] + xi[k] * errorIm[k])
                im[k] = step * (xr[k] * errorIm[k] - xi[k] * errorRe[k])
            }
            // Only the first half is a real echo path; the rest is wrap-around.
            toTime()
            re.fill(0f, BLOCK)
            im.fill(0f)
            Fft.forward(re, im)
            for (k in 0 until BINS) {
                learning.re[i][k] += re[k]
                learning.im[i][k] += im[k]
            }
        }
    }

    /** From the first [BINS] of re and im to real sound in re. */
    private fun toTime() {
        for (k in 1 until BLOCK) {
            re[SIZE - k] = re[k]
            im[SIZE - k] = -im[k]
        }
        // The inverse is the forward transform with im negated, divided by the size.
        for (k in im.indices) im[k] = -im[k]
        Fft.forward(re, im)
        for (k in re.indices) re[k] /= SIZE
    }

    private class Filter {
        val re = Array(PARTS) { FloatArray(BINS) }
        val im = Array(PARTS) { FloatArray(BINS) }

        fun copyFrom(other: Filter) {
            for (i in 0 until PARTS) {
                other.re[i].copyInto(re[i])
                other.im[i].copyInto(im[i])
            }
        }
    }

    /**
     * Compares what is left after subtracting with what usually is: a share of the echo ("leak"), or the room's own
     * noise. Speech raises many bands at once.
     */
    private class Detector {
        val leak = FloatArray(BANDS) { 1f } // assume nothing is removed until shown otherwise
        private val floor = FloatArray(BANDS) { 1e-7f }
        private val echoLevel = FloatArray(BANDS)
        private val recentEcho = FloatArray(8)
        private var blocks = 0
        private var startAllowance = 1f
        private val lastLeft = FloatArray(BLOCK)
        private val lastEcho = FloatArray(BLOCK)
        private val re = FloatArray(SIZE)
        private val im = FloatArray(SIZE)
        private val left = FloatArray(BANDS)
        private val echo = FloatArray(BANDS)

        fun next(
            leftSound: FloatArray,
            echoSound: FloatArray,
        ): Float {
            bands(lastLeft, leftSound, left)
            bands(lastEcho, echoSound, echo)
            // The phone's amplifier changes its gain as a sentence starts, so for a moment less is removed.
            val loudness = echo.sum()
            startAllowance = max(1f, startAllowance * 0.7f)
            if (loudness > 1e-6f && loudness > 10 * recentEcho.max()) startAllowance = START_ALLOWANCE
            recentEcho[blocks++ % recentEcho.size] = loudness
            var score = 0f
            for (b in 0 until BANDS) {
                echoLevel[b] = max(echo[b], echoLevel[b] * 0.5f)
                val fromEcho = leak[b] * echoLevel[b]
                val unexplained = left[b] / (fromEcho * startAllowance + floor[b])
                score += (ln(max(unexplained, 1e-6f)) / LN2).coerceIn(-1f, 5f)
                val ratio = left[b] / (fromEcho + floor[b])
                if (fromEcho > floor[b]) {
                    leak[b] = (leak[b] * if (ratio > 1f) 1.02f else 0.96f).coerceIn(LEAST_LEAK, 1f)
                } else {
                    floor[b] = if (left[b] > floor[b]) floor[b] * 1.02f else 0.9f * floor[b] + 0.1f * left[b]
                    floor[b] = max(floor[b], 1e-9f)
                }
            }
            return score / BANDS
        }

        private fun bands(
            last: FloatArray,
            now: FloatArray,
            out: FloatArray,
        ) {
            for (i in 0 until BLOCK) {
                re[i] = last[i] * WINDOW[i]
                re[BLOCK + i] = now[i] * WINDOW[BLOCK + i]
            }
            im.fill(0f)
            now.copyInto(last)
            Fft.forward(re, im)
            for (b in 0 until BANDS) {
                var sum = 0f
                for (k in EDGES[b] until EDGES[b + 1]) sum += re[k] * re[k] + im[k] * im[k]
                out[b] = sum / (EDGES[b + 1] - EDGES[b]) / (BLOCK * BLOCK)
            }
        }

        companion object {
            const val LEAST_LEAK = 1e-3f
            private const val START_ALLOWANCE = 30f
            private val EDGES =
                intArrayOf(300, 500, 700, 1000, 1400, 1900, 2600, 3500, 4800)
                    .map { it * SIZE / MicCapture.SAMPLE_RATE }
                    .toIntArray()
            private val WINDOW = FloatArray(SIZE) { (0.5 - 0.5 * cos(2 * PI * it / SIZE)).toFloat() }
            private val LN2 = ln(2f)
        }
    }

    companion object {
        /** 32 ms, one microphone frame. */
        const val BLOCK = MicCapture.FRAME_SIZE
        private const val SIZE = 2 * BLOCK
        private const val BINS = BLOCK + 1

        /** 192 ms: about 100 ms until the sound reaches the microphone on the S10, then the room. */
        private const val PARTS = 6
        private const val BANDS = 8
        private const val RATE = 0.6f
        private const val SILENCE = 1e-2f

        /** One second. On the S10 most of the voice is gone by then. */
        private const val LEARN_BLOCKS = 32

        /** It looks three times, each more exactly, at this many loud blocks. */
        private val LOOK_BLOCKS = intArrayOf(4, 8, 16)
        private const val TRIES = 3
        private const val LOUD = 1e-3f

        /** In samples: past a millisecond something else is wrong. */
        private const val FURTHEST = 16
        private const val STEPS = 8
        private const val SAME_PATH = 0.5f
        private const val KERNEL = 12

        /** Looks back over about three seconds of Radio talking, longer than most interruptions. */
        private const val EXPLAINED_RATE = 0.01f
        private const val TRUSTED = 0.6f
        private const val VERSION = 1
        private const val SAVED_BYTES = 4 + 4 * (2 * PARTS * BINS + BANDS)

        private fun energy(x: FloatArray): Float {
            var sum = 0f
            for (v in x) sum += v * v
            return sum
        }
    }

    /** In-place radix-2 transform of [SIZE] points. */
    private object Fft {
        private val COS = FloatArray(SIZE / 2) { cos(2 * PI * it / SIZE).toFloat() }
        private val SIN = FloatArray(SIZE / 2) { -sin(2 * PI * it / SIZE).toFloat() }
        private val SHIFT = Integer.numberOfLeadingZeros(SIZE) + 1

        fun forward(
            re: FloatArray,
            im: FloatArray,
        ) {
            for (i in 0 until SIZE) {
                val j = Integer.reverse(i) ushr SHIFT
                if (j > i) {
                    re[i] = re[j].also { re[j] = re[i] }
                    im[i] = im[j].also { im[j] = im[i] }
                }
            }
            var half = 1
            while (half < SIZE) {
                val stride = SIZE / (2 * half)
                for (start in 0 until SIZE step 2 * half) {
                    for (k in 0 until half) {
                        val c = COS[k * stride]
                        val s = SIN[k * stride]
                        val a = start + k
                        val b = a + half
                        val tr = re[b] * c - im[b] * s
                        val ti = re[b] * s + im[b] * c
                        re[b] = re[a] - tr
                        im[b] = im[a] - ti
                        re[a] += tr
                        im[a] += ti
                    }
                }
                half *= 2
            }
        }
    }
}
