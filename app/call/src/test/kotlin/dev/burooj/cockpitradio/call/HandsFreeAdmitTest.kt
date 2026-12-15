package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * PR #56 round 1 (Opus 4): a stop's words admitted while a newer stretch is under way. A command the spotter heard in
 * that newer stretch is the newer stretch's alone: it must not act on the stop's words as well.
 */
class HandsFreeAdmitTest {
    private val settings = CallSettings(handsFree = true)

    @Test fun `a "send now" heard in a newer stretch that proves to be another voice doesn't send the stop's words at once`() {
        val turns = HandsFreeTurns(settings)
        turns.speechStarted(6_000, replyPlaying = false)
        turns.keyword(6_700, Keyword.SendNow, replyPlaying = false)
        // The stop's words, said from 4.8 s to 5.8 s, are admitted while the newer stretch goes on.
        assertNull(turns.admit(6_800, startedAt = 4_800, endedAt = 5_800, text = "what about Friday").turn)
        // The newer stretch was someone else's: its "send now" goes with it.
        val step = turns.otherVoice(7_000, endedAt = 6_900)
        assertNull("sent at once, at 7.0 s", step.turn)
        assertEquals("sent after the usual pause", "what about Friday", turns.tick(5_800 + settings.turnModelMaxPauseMs).turn)
    }
}
