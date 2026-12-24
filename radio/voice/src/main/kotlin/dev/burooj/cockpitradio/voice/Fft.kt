package dev.burooj.cockpitradio.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** In-place radix-2 transform of [size] points, a power of two. */
internal class Fft(
    private val size: Int,
) {
    private val cosines = FloatArray(size / 2) { cos(2 * PI * it / size).toFloat() }
    private val sines = FloatArray(size / 2) { -sin(2 * PI * it / size).toFloat() }
    private val shift = Integer.numberOfLeadingZeros(size) + 1

    fun forward(
        re: FloatArray,
        im: FloatArray,
    ) {
        for (i in 0 until size) {
            val j = Integer.reverse(i) ushr shift
            if (j > i) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var half = 1
        while (half < size) {
            val stride = size / (2 * half)
            for (start in 0 until size step 2 * half) {
                for (k in 0 until half) {
                    val c = cosines[k * stride]
                    val s = sines[k * stride]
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
