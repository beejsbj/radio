package dev.burooj.cockpitradio.cues

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Mono 16-bit audio held in memory: a rendered cue. */
class Clip(val sampleRate: Int, val samples: ShortArray) {
    val durationMs: Long get() = samples.size * 1_000L / sampleRate

    /** The same audio at [rate] Hz (linear interpolation), so the track can run at the device's own rate. */
    fun resampled(rate: Int): Clip {
        if (rate == sampleRate || samples.isEmpty()) return this
        val out = ShortArray((samples.size.toLong() * rate / sampleRate).toInt())
        val step = sampleRate.toDouble() / rate
        for (i in out.indices) {
            val pos = i * step
            val a = pos.toInt().coerceAtMost(samples.lastIndex)
            val b = (a + 1).coerceAtMost(samples.lastIndex)
            val frac = pos - a
            out[i] = (samples[a] * (1 - frac) + samples[b] * frac).toInt().toShort()
        }
        return Clip(rate, out)
    }

    /**
     * Without the silence a speech engine leaves at either end, bar a short margin: the start of a
     * cue is what Burooj waits for, so leading silence is latency.
     */
    fun trimmed(threshold: Int = 300, marginMs: Int = 15): Clip {
        val margin = sampleRate * marginMs / 1_000
        val first = samples.indexOfFirst { abs(it.toInt()) > threshold }
        if (first < 0) return this
        val last = samples.indexOfLast { abs(it.toInt()) > threshold }
        val from = (first - margin).coerceAtLeast(0)
        val to = (last + margin + 1).coerceAtMost(samples.size)
        return Clip(sampleRate, samples.copyOfRange(from, to))
    }
}

/** 16-bit PCM mono WAV, the format cues are kept in: any player opens them. */
object Wav {
    fun encode(clip: Clip): ByteArray {
        val data = ByteBuffer.allocate(clip.samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        clip.samples.forEach { data.putShort(it) }
        val out = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + data.capacity()).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        header.putInt(clip.sampleRate).putInt(clip.sampleRate * 2).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(data.capacity())
        out.write(header.array())
        out.write(data.array())
        return out.toByteArray()
    }

    /** The clip in [bytes], or null when it isn't 16-bit PCM mono WAV. */
    fun decode(bytes: ByteArray): Clip? = try {
        decodeChunks(bytes)
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private fun decodeChunks(bytes: ByteArray): Clip? {
        if (bytes.size < 44) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null
        var pos = 12
        var rate = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = buf.getInt(pos + 4)
            val body = pos + 8
            if (size < 0) return null
            when (id) {
                "fmt " -> {
                    if (size < 16 || body + size > bytes.size) return null
                    val format = buf.getShort(body).toInt()
                    val channels = buf.getShort(body + 2).toInt()
                    rate = buf.getInt(body + 4)
                    val bits = buf.getShort(body + 14).toInt()
                    if (format != 1 || channels != 1 || bits != 16) return null
                }
                "data" -> {
                    if (rate <= 0) return null
                    val n = minOf(size, bytes.size - body) / 2
                    val samples = ShortArray(n) { buf.getShort(body + it * 2) }
                    return Clip(rate, samples)
                }
            }
            pos = body + size + (size and 1)
        }
        return null
    }

    /** Signed little-endian PCM16 bytes, as the speech engine returns them. */
    fun fromPcm16(sampleRate: Int, pcm16: ByteArray): Clip {
        val buf = ByteBuffer.wrap(pcm16).order(ByteOrder.LITTLE_ENDIAN)
        return Clip(sampleRate, ShortArray(pcm16.size / 2) { buf.getShort(it * 2) })
    }
}
