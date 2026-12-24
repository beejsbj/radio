package dev.burooj.cockpitradio.wake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WakeRetriesTest {
    @Test
    fun `it never gives up, and asks him for a tap once`() {
        val retries = WakeRetries()
        val tries = (1..8).map { retries.failed() }
        assertEquals(listOf(2_000L, 10_000L, 30_000L, 120_000L, 120_000L), tries.take(5).map { it.waitMs })
        assertTrue(tries.all { it.waitMs <= 120_000 })
        assertEquals(listOf(4), tries.indices.filter { tries[it].askForTap }.map { it + 1 })
    }

    @Test
    fun `failures with listening in between don't add up`() {
        val retries = WakeRetries()
        repeat(20) {
            assertFalse(retries.failed().askForTap)
            assertTrue(retries.failing)
            retries.hearing()
            assertFalse(retries.failing)
        }
    }
}
