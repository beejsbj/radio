package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** T-237: the per-reply count of gaps and of the time they add up to. */
class GapCounterTest {
    private fun counter(vararg chunks: Pair<Long, Long>) = GapCounter().apply { chunks.forEach { (at, plays) -> chunk(at, plays) } }

    @Test fun `a reply that renders faster than it plays has no gaps`() {
        // 500 ms of audio every 300 ms: the queue only grows.
        val c = counter(0L to 500L, 300L to 500L, 600L to 500L, 900L to 500L)

        assertEquals(0, c.gaps)
        assertEquals(0L, c.gapMs)
    }

    @Test fun `a chunk that arrives after the queue played out is a gap, as long as the wait`() {
        // 0-500 plays, the next arrives at 900: 400 ms of silence.
        val c = counter(0L to 500L, 900L to 500L)

        assertEquals(1, c.gaps)
        assertEquals(400L, c.gapMs)
    }

    @Test fun `gaps add up, and a chunk arriving as the queue ends is not one`() {
        val c = counter(
            0L to 500L,
            500L to 500L,     // arrives exactly as the first ends: no gap
            1_300L to 500L,   // the second ended at 1000: 300 ms
            1_800L to 500L,   // the third ended at 1800: none
            2_600L to 500L,   // the fourth ended at 2300: 300 ms
        )

        assertEquals(2, c.gaps)
        assertEquals(600L, c.gapMs)
    }

    @Test fun `a reply that renders almost twice as slowly as it plays gaps at every chunk after its first window`() {
        // The measured case (T-231, silent track): each 500 ms of audio takes 935 ms to render.
        val c = GapCounter()
        var at = 935L
        repeat(10) { c.chunk(at, 500); at += 935 }

        assertEquals("every chunk but the first comes late", 9, c.gaps)
        assertEquals(9 * 435L, c.gapMs)
    }

    @Test fun `a reply with no audio has none`() {
        assertEquals(0, GapCounter().gaps)
        assertEquals(0L, GapCounter().gapMs)
    }
}
