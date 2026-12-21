package dev.burooj.cockpitradio.voice

import kotlin.math.PI
import kotlin.math.sin

/** Radio's two rising notes introduce a verified bot report, whatever the bot found.
 *  Part of the reading itself, even with optional cues off. Mono signed PCM16, little endian. */
internal object ResultChime {
    fun prepend(pcm16: ByteArray, sampleRate: Int): ByteArray {
        require(pcm16.isNotEmpty() && pcm16.size % 2 == 0 && sampleRate > 0)
        fun frames(ms: Int) = sampleRate * ms / 1000
        val prefix = frames(260) * 2
        val out = ByteArray(prefix + pcm16.size)
        val length = frames(90)
        val ramp = maxOf(1, frames(8))
        fun note(start: Int, hz: Int) {
            for (i in 0 until length) {
                val gain = minOf(i, length - 1 - i, ramp).toDouble() / ramp
                val sample = (8_000 * gain * sin(2 * PI * hz * i / sampleRate)).toInt()
                val index = (start + i) * 2
                out[index] = sample.toByte()
                out[index + 1] = (sample shr 8).toByte()
            }
        }
        note(0, 660)
        note(frames(120), 990)
        return pcm16.copyInto(out, prefix)
    }
}
