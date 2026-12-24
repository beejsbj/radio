package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PlayedSoundTest {
    private fun tone(
        rate: Int,
        hz: Double,
        samples: Int,
    ) = ShortArray(samples) { (sin(2 * PI * hz * it / rate) * 16_000).toInt().toShort() }

    @Test
    fun `changing the rate in uneven pieces keeps a tone whole`() {
        val from = 24_000
        val sound = tone(from, 440.0, from)
        val resampler = Resampler(from, 16_000)
        val out = mutableListOf<Float>()
        var at = 0
        for (piece in generateSequence(1) { (it * 7) % 997 + 1 }) {
            if (at >= sound.size) break
            val count = minOf(piece, sound.size - at)
            out += resampler.push(sound, at, count).toList()
            at += count
        }
        assertTrue(abs(out.size - 16_000) < 40, "${out.size} samples")
        // The right pitch and size, and no clicks: it matches a clean tone everywhere, once shifted by the filter's delay.
        val want = FloatArray(16_000) { (sin(2 * PI * 440.0 * it / 16_000) * 16_000 / 32_768).toFloat() }
        val best = (0..40).minOf { shift -> (1_000 until 15_000).maxOf { abs(out[it] - want[it - shift]) } }
        assertTrue(best < 0.05f, "off by $best")
    }

    @Test
    fun `gives back what was playing at the moment asked for`() {
        val played = PlayedSound()
        val second = 1_000_000_000L
        played.startTrack(this, 16_000, volume = 0.5f, nowNanos = 0) { PlayedSound.Heard(frame = 16_000, atNanos = second) }
        played.append(this, ShortArray(32_000) { (it % 1_000).toShort() }, 0, 32_000)
        val out = FloatArray(512)
        assertTrue(played.read(second / 2, out))
        val at = 8_000 + PlayedSound.LEAD
        assertEquals((at % 1_000) / 32_768f * 0.5f, out[0], 1e-6f)
        played.endTrack("a sound that had already lost its place")
        // The next frame follows on exactly, even if Android's timestamp is a little off.
        assertTrue(played.read(second / 2 + 32_050_000, out))
        assertEquals(((at + 512) % 1_000) / 32_768f * 0.5f, out[0], 1e-6f)
    }

    @Test
    fun `nothing playing is silence`() {
        val played = PlayedSound()
        val out = FloatArray(512) { 1f }
        assertFalse(played.read(0, out))
        assertTrue(out.all { it == 0f })
    }

    @Test
    fun `it says which speaker plays, and remembers it between tracks`() {
        val played = PlayedSound()
        val out = FloatArray(512)
        var speaker: Int? = null
        played.startTrack(this, 16_000, volume = 1f, nowNanos = 0, speaker = { speaker }) { PlayedSound.Heard(0, 0) }
        played.read(0, out)
        assertEquals(null, played.speaker)
        speaker = 7
        played.read(0, out)
        assertEquals(7, played.speaker)
        speaker = 8
        repeat(16) { played.read(0, out) }
        assertEquals(8, played.speaker)
        speaker = null
        played.read(0, out)
        played.endTrack(this)
        assertEquals(8, played.speaker)
    }
}
