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

    @Test fun `a stop's own "send now" sends the words before it at once, and the newer stretch keeps its own pause`() {
        // PR #56 round 2 (CodeRabbit): the older command acts on the older words only.
        val turns = HandsFreeTurns(settings)
        turns.speechStarted(1_000, replyPlaying = false)
        assertNull(turns.segment(CallEvent.SpeechSegment(2_550, 1_000, 2_000, "what about Friday")).turn)
        // A newer stretch starts; then the stop's words, said before it, are admitted: only "send now".
        turns.speechStarted(4_000, replyPlaying = false)
        assertEquals("the older words go now", "what about Friday",
            turns.admit(4_400, startedAt = 3_000, endedAt = 3_500, text = "send now").turn)
        // The newer stretch's words wait for their own pause.
        assertNull("not sent at once", turns.segment(CallEvent.SpeechSegment(5_550, 4_000, 5_000, "and Saturday")).turn)
        assertEquals("and Saturday", turns.tick(5_000 + settings.turnModelMaxPauseMs).turn)
    }
}
