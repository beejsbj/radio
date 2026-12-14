package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** T-216: the audio of the stretch being said, kept in memory for the own-voice check. */
class StretchAudioTest {
    private fun frames(audio: StretchAudio, from: Int, count: Int) {
        val frame = FloatArray(count) { (from + it).toFloat() }
        audio.append(frame, count)
    }

    @Test fun `a stretch holds half a second from before speech began, and ends at the pause`() {
        val audio = StretchAudio()
        frames(audio, 0, 20_000) // 1.25 s before the detector hears speech
        audio.begin()
        frames(audio, 20_000, 16_000)
        audio.end(4_800) // the detector's 300 ms of silence
        frames(audio, 36_000, 8_000) // after the pause: not this stretch

        val taken = audio.take()!!
        assertEquals(8_000 + 16_000 - 4_800, taken.size)
        assertEquals(12_000f, taken.first())
        assertEquals(31_199f, taken.last())
    }

    @Test fun `a stretch is taken once`() {
        val audio = StretchAudio()
        audio.begin()
        frames(audio, 0, 1_000)
        assertArrayEquals(FloatArray(1_000) { it.toFloat() }, audio.take(), 0f)
        assertNull(audio.take())
    }

    @Test fun `a long stretch keeps its first thirty seconds`() {
        val audio = StretchAudio(maxSamples = 10_000)
        audio.begin()
        frames(audio, 0, 25_000)
        assertEquals(10_000, audio.take()!!.size)
    }
}
