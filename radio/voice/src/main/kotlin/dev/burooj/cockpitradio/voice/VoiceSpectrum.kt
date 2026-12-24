package dev.burooj.cockpitradio.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow

/**
 * What a voice-print model looks at: the loudness of 80 bands of pitch, a hundred times a second, each band around its own
 * average. The same numbers as Kaldi's `fbank`, which the model was trained on.
 */
internal class VoiceSpectrum {
    private val fft = Fft(SIZE)

    /** One row of [BANDS] for every 10 ms of [sound], in one array. Empty when it is under 25 ms long. */
    fun of(sound: FloatArray): FloatArray {
        val rows = if (sound.size < WINDOW) 0 else 1 + (sound.size - WINDOW) / STEP
        val out = FloatArray(rows * BANDS)
        val re = FloatArray(SIZE)
        val im = FloatArray(SIZE)
        for (row in 0 until rows) {
            val from = row * STEP
            var mean = 0f
            for (i in 0 until WINDOW) mean += sound[from + i]
            mean /= WINDOW
            re.fill(0f)
            im.fill(0f)
            for (i in 0 until WINDOW) {
                val before = sound[from + maxOf(i - 1, 0)] - mean
                re[i] = (sound[from + i] - mean - EMPHASIS * before) * SHAPE[i]
            }
            fft.forward(re, im)
            for (band in 0 until BANDS) {
                var energy = 0f
                val weights = WEIGHTS[band]
                for (k in weights.indices) {
                    val bin = FIRST_BIN[band] + k
                    energy += weights[k] * (re[bin] * re[bin] + im[bin] * im[bin])
                }
                out[row * BANDS + band] = ln(maxOf(energy, LEAST))
            }
        }
        for (band in 0 until BANDS) {
            var sum = 0.0
            for (row in 0 until rows) sum += out[row * BANDS + band]
            val average = (sum / rows).toFloat()
            for (row in 0 until rows) out[row * BANDS + band] -= average
        }
        return out
    }

    companion object {
        const val BANDS = 80
        private const val SIZE = 512
        private const val WINDOW = 400
        private const val STEP = 160
        private const val EMPHASIS = 0.97f
        private const val LEAST = 1.1920929e-7f

        private val SHAPE = FloatArray(WINDOW) { (0.5 - 0.5 * cos(2 * PI * it / (WINDOW - 1))).pow(0.85).toFloat() }

        private fun mel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)

        /** Each band's weights for the frequencies it covers, from [FIRST_BIN] on. */
        private val WEIGHTS: List<FloatArray>
        private val FIRST_BIN: IntArray

        init {
            val low = mel(20.0)
            val width = (mel(MicCapture.SAMPLE_RATE / 2.0) - low) / (BANDS + 1)
            val bins =
                List(BANDS) { band ->
                    val centre = low + (band + 1) * width
                    (0 until SIZE / 2)
                        .map { it to 1 - abs(mel(it * MicCapture.SAMPLE_RATE / SIZE.toDouble()) - centre) / width }
                        .filter { it.second > 0 }
                }
            WEIGHTS = bins.map { band -> FloatArray(band.size) { band[it].second.toFloat() } }
            FIRST_BIN = IntArray(BANDS) { bins[it].firstOrNull()?.first ?: 0 }
        }
    }
}
