package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Which voice replies may play by themselves while a conversation is on screen (T-224): only one that
 * arrived live, after the screen came on, and that nothing has played yet. Catch-up, history, scrolling
 * back, a stream replay and a reply a push already played are all just "older".
 */
class LiveReplyGateTest {
    private val opened = Instant.parse("2026-12-13T10:00:00Z").toEpochMilli()
    private fun at(offsetSeconds: Long) = Instant.ofEpochMilli(opened + offsetSeconds * 1_000).toString()

    private fun gate() = LiveReplyGate(openedAtMs = opened)

    @Test fun `a reply that arrives after the screen came on plays`() {
        assertTrue(gate().admit("r1", at(3), alreadyHeard = false))
    }

    @Test fun `a reply from before the screen came on never plays, however it reaches the phone`() {
        // Catch-up, a stream replay after reconnecting, and scrolling back all deliver replies made earlier.
        val gate = gate()
        assertFalse(gate.admit("old1", at(-3_600), alreadyHeard = false))
        assertFalse(gate.admit("old2", at(-60), alreadyHeard = false))
    }

    @Test fun `a reply a push already played does not play again on coming back to the screen`() {
        assertFalse(gate().admit("r1", at(3), alreadyHeard = true))
    }

    @Test fun `the same reply arriving twice plays once`() {
        val gate = gate()
        assertTrue(gate.admit("r1", at(3), alreadyHeard = false))
        assertFalse(gate.admit("r1", at(3), alreadyHeard = false))
    }

    @Test fun `a few seconds of clock difference between the phone and the plugin do not lose a live reply`() {
        assertTrue(gate().admit("r1", at(-2), alreadyHeard = false))
        assertFalse(gate().admit("r2", at(-10), alreadyHeard = false))
    }

    @Test fun `a reply with no readable time is never played by itself`() {
        assertFalse(gate().admit("r1", null, alreadyHeard = false))
        assertFalse(gate().admit("r2", "not a time", alreadyHeard = false))
    }

    @Test fun `coming back to the screen makes a new gate that starts afresh`() {
        val first = gate()
        assertTrue(first.admit("r1", at(3), alreadyHeard = false))
        val later = LiveReplyGate(openedAtMs = opened + 600_000)
        assertEquals("what the first visit heard is older than the second", false, later.admit("r1", at(3), alreadyHeard = false))
    }
}
