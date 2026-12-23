package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SpeechLevelTest {
    private fun tone(peak: Float) = FloatArray(512) { (peak * sin(2 * PI * 440 * it / 16_000)).toFloat() }

    private fun FloatArray.peak() = maxOf { abs(it) }

    @Test
    fun `quiet speech is raised, but silence stays quiet`() {
        val level = SpeechLevel(maxGain = 30f)
        val quiet = List(5) { tone(0.004f).also(level::raise) }
        assertTrue(quiet.last().peak() in 0.1f..0.13f)
        val silence = FloatArray(512).also(level::raise)
        assertEquals(0f, silence.peak())
    }

    @Test
    fun `a sudden loud voice after silence is never distorted`() {
        val level = SpeechLevel(maxGain = 30f)
        repeat(50) { level.raise(tone(0.001f)) }
        assertTrue(tone(0.9f).also(level::raise).peak() <= 0.91f)
        assertTrue(tone(0.2f).also(level::raise).peak() <= 0.31f)
    }
}
