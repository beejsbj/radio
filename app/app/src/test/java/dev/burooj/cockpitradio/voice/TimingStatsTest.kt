package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The bake-off's table is built from these numbers, so they are checked against hand-worked cases. */
class TimingStatsTest {
    @Test fun `the median of an odd count is the middle value`() {
        assertEquals(30.0, TimingStats.median(listOf(50.0, 10.0, 30.0)), 0.0)
    }

    @Test fun `the median of an even count is the mean of the middle two`() {
        assertEquals(25.0, TimingStats.median(listOf(40.0, 10.0, 30.0, 20.0)), 0.0)
    }

    @Test fun `p90 is the nearest rank, so ten samples give the ninth`() {
        val samples = (1..10).map { it * 100.0 }.shuffled()
        assertEquals(900.0, TimingStats.percentile(samples, 90), 0.0)
    }

    @Test fun `p90 of fifty samples is the forty-fifth`() {
        val samples = (1..50).map { it.toDouble() }.shuffled()
        assertEquals(45.0, TimingStats.percentile(samples, 90), 0.0)
    }

    @Test fun `a single sample is its own median and p90`() {
        assertEquals(7.0, TimingStats.median(listOf(7.0)), 0.0)
        assertEquals(7.0, TimingStats.percentile(listOf(7.0), 90), 0.0)
    }

    @Test fun `the summary reports the count, median, p90, fastest and slowest`() {
        val summary = TimingStats.summarize((1..10).map { it * 100.0 })
        assertEquals(TimingStats.Summary(count = 10, median = 550.0, p90 = 900.0, min = 100.0, max = 1000.0), summary)
    }

    @Test fun `no samples is an error, not a zero`() {
        assertThrows(IllegalArgumentException::class.java) { TimingStats.median(emptyList()) }
    }
}
