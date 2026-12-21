package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ResultChimeTest {
    @Test fun twoRisingNotesThenAShortPauseThenTheOriginalSpeech() {
        for (rate in listOf(24_000, 44_100)) {
            val speech = byteArrayOf(1, 2, 3, 4)
            val audio = ResultChime.prepend(speech, rate)
            val samples = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            fun frames(ms: Int) = rate * ms / 1000
            fun cycles(from: Int, to: Int) = (frames(from) + 1 until frames(to)).count {
                samples[it - 1] <= 0 && samples[it] > 0
            }
            fun quiet(from: Int, to: Int) = (frames(from) until frames(to)).all { samples[it].toInt() == 0 }
            assertTrue(cycles(0, 90) in 59..60)
            assertTrue(quiet(90, 120))
            assertTrue(cycles(120, 210) in 89..90)
            assertTrue(quiet(210, 260))
            assertArrayEquals(speech, audio.copyOfRange(frames(260) * 2, audio.size))
        }
    }
}
