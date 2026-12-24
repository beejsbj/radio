package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class SoundsTest {
    @Test
    fun `each sound is short, soft and starts and ends without a click`() {
        for (sound in Sound.entries) {
            val notes = Sounds.notes(sound)
            assertTrue(notes.size in 1..Sounds.RATE / 2, "$sound lasts under half a second")
            assertTrue(notes.maxOf { abs(it.toInt()) } < 0.2 * Short.MAX_VALUE, "$sound is soft")
            assertTrue(abs(notes.first().toInt()) < 100 && abs(notes.last().toInt()) < 200, "$sound has soft edges")
        }
    }

    @Test
    fun `no two sounds are the same`() {
        assertEquals(Sound.entries.size, Sound.entries.map { Sounds.notes(it).toList() }.distinct().size)
    }
}
