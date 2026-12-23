package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TurnEndDeciderTest {
    @Test
    fun `empty text closes quickly`() {
        val d = TurnEndDecider.decide("   ", smartTurnProbability = 0.1f)
        assertEquals(TurnEndDecider.Reason.EMPTY, d.reason)
        assertEquals(TurnEndDecider.EMPTY_WAIT_MS, d.waitMoreMs)
    }

    @Test
    fun `dangling words wait past a 3 second thinking pause even if Smart Turn looks complete`() {
        for (phrase in listOf("Remind me to", "Turn on the", "Send a message to", "I want pizza and", "Because")) {
            assertTrue(TurnEndDecider.looksUnfinished(phrase), "expected unfinished: $phrase")
            val d = TurnEndDecider.decide(phrase, smartTurnProbability = 0.95f)
            assertEquals(TurnEndDecider.Reason.DANGLING_WORD, d.reason, phrase)
            assertTrue(d.waitMoreMs > 3_000L, "must survive 3 s pause for: $phrase")
        }
    }

    @Test
    fun `trailing comma or ellipsis waits past a 3 second pause`() {
        for (phrase in listOf("Check my calendar,", "Set a timer...", "Wait…", "Message Sarah -")) {
            assertTrue(TurnEndDecider.looksUnfinished(phrase), phrase)
            val d = TurnEndDecider.decide(phrase, smartTurnProbability = 0.9f)
            assertEquals(TurnEndDecider.Reason.INCOMPLETE_PUNCTUATION, d.reason, phrase)
            assertTrue(d.waitMoreMs > 3_000L, phrase)
        }
    }

    @Test
    fun `incomplete prosody from Smart Turn waits past a 3 second pause`() {
        val phrase = "Remind me to buy"
        assertFalse(TurnEndDecider.looksUnfinished(phrase))
        val d = TurnEndDecider.decide(phrase, smartTurnProbability = 0.25f)
        assertEquals(TurnEndDecider.Reason.INCOMPLETE_PROSODY, d.reason)
        assertTrue(d.waitMoreMs > 3_000L)
    }

    @Test
    fun `confident complete turn finishes promptly`() {
        val d = TurnEndDecider.decide("What time is it tomorrow?", smartTurnProbability = 0.85f)
        assertEquals(TurnEndDecider.Reason.COMPLETE_CONFIDENT, d.reason)
        assertEquals(TurnEndDecider.CONFIDENT_COMPLETE_WAIT_MS, d.waitMoreMs)
    }

    @Test
    fun `moderately complete turn finishes slightly more patiently`() {
        val d = TurnEndDecider.decide("Turn off the kitchen light.", smartTurnProbability = 0.55f)
        assertEquals(TurnEndDecider.Reason.COMPLETE, d.reason)
        assertEquals(TurnEndDecider.COMPLETE_WAIT_MS, d.waitMoreMs)
    }

    @Test
    fun `missing Smart Turn falls back cleanly`() {
        val complete = TurnEndDecider.decide("Open the calendar.", smartTurnProbability = null)
        assertEquals(TurnEndDecider.Reason.COMPLETE_NO_MODEL, complete.reason)
        assertEquals(TurnEndDecider.NO_MODEL_COMPLETE_WAIT_MS, complete.waitMoreMs)

        val incomplete = TurnEndDecider.decide("Open the", smartTurnProbability = null)
        assertEquals(TurnEndDecider.Reason.DANGLING_WORD, incomplete.reason)
        assertTrue(incomplete.waitMoreMs > 3_000L)
    }

    @Test
    fun `joinStretches combines phrases cleanly without double spaces`() {
        assertEquals("hello world", TurnEndDecider.joinStretches("hello", "world"))
        assertEquals("hello world", TurnEndDecider.joinStretches("  hello  ", "  world "))
        assertEquals("world", TurnEndDecider.joinStretches("", "world"))
        assertEquals("hello", TurnEndDecider.joinStretches("hello", "   "))
    }

    @Test
    fun `a request that ends on on is answered without a long wait`() {
        val decision = TurnEndDecider.decide("turn the flashlight on", 0.9f)
        assertEquals(TurnEndDecider.Reason.COMPLETE_CONFIDENT, decision.reason)
        assertEquals(TurnEndDecider.DANGLING_TEXT_WAIT_MS, TurnEndDecider.decide("remind me to", 0.9f).waitMoreMs)
    }
}
