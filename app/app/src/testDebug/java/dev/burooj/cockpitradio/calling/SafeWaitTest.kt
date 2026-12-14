package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The probe's waits between and before replies: someone picking the phone up ends them at once. */
class SafeWaitTest {
    @Test fun `a wait that stays safe lasts its whole time, and is checked all along`() = runTest {
        var checks = 0

        val stopped = waitWhileSafe(8_000, 500, { checks++; null })

        assertNull(stopped)
        assertEquals(8_000L, currentTime)
        assertEquals("before the wait and after each half second", 17, checks)
    }

    @Test fun `the phone being picked up during a wait ends it within a poll, not at the end`() = runTest {
        // Safe at 0, 500, 1000; unsafe by 1500: someone woke the screen in the middle of the 8 s delay.
        var checks = 0

        val stopped = waitWhileSafe(8_000, 500, { if (++checks > 3) "the screen is on" else null })

        assertEquals("the screen is on", stopped)
        assertEquals(1_500L, currentTime)
    }

    @Test fun `a phone that is unsafe from the start isn't waited on at all`() = runTest {
        assertEquals("the phone is unlocked", waitWhileSafe(3_000, 500, { "the phone is unlocked" }))
        assertEquals(0L, currentTime)
    }

    @Test fun `no wait is just a check`() = runTest {
        assertNull(waitWhileSafe(0, 500, { null }))
        assertEquals(0L, currentTime)
    }
}
