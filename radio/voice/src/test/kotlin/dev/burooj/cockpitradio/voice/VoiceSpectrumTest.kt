package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceSpectrumTest {
    @Test
    fun `gives the numbers the model was trained on`() {
        // From kaldi-native-fbank 1.x for the same sound: 80 bands, no dither, then each band's average taken off.
        val sound =
            FloatArray(16_000) { i ->
                val voice = 0.3 * sin(2 * PI * 220 * i / 16_000) * (1 + sin(2 * PI * 3 * i / 16_000)) / 2
                (voice + 0.05 * sin(2 * PI * 3_100 * i / 16_000) + 0.01 * ((i * 7_919L % 1_000) / 500.0 - 1)).toFloat()
            }
        val out = VoiceSpectrum().of(sound)
        assertEquals(98 * 80, out.size)
        val expected = mapOf((0 to 0) to 2.4942f, (0 to 9) to 1.3545f, (40 to 3) to 2.3026f, (40 to 40) to 0.6341f, (60 to 62) to 0.1019f)
        for ((at, value) in expected) assertEquals(value, out[at.first * 80 + at.second], 0.02f, "$at")
        assertEquals(0, VoiceSpectrum().of(FloatArray(399)).size)
    }
}
