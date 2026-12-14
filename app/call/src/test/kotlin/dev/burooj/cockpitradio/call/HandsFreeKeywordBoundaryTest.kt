package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T-241 (Sonnet's delta check of PR #12, finding 2): a transcript that ends in a command phrase
 * waits [HandsFreeTurns.KEYWORD_WAIT_MS] for the spotter to confirm it. A hit at exactly the end of
 * the wait used to be confirmed or missed depending on whether the hit or the tick was handled
 * first, which changed whether the phrase was stripped from the turn that went to the bot.
 */
class HandsFreeKeywordBoundaryTest {
    private val settings = CallSettings(handsFree = true)

    /** "add eggs send now": a stretch from 1000 to 2250, its transcript in at 2550, which ends in
     *  "send now" and waits for the spotter until 3550. Returns the turn texts, in order sent. */
    private fun run(hitAt: Long, hitFirst: Boolean): List<String> {
        val turns = HandsFreeTurns(settings)
        val sent = mutableListOf<String>()
        fun take(step: HandsFreeTurns.Step) { step.turn?.let { sent += it } }
        take(turns.speechStarted(1_000, replyPlaying = false))
        take(turns.segment(CallEvent.SpeechSegment(2_550, 1_000, 2_250, "add eggs send now")))
        // The turn model says the speech is complete; only the unconfirmed phrase holds the turn.
        take(turns.verdict(CallEvent.TurnModelVerdict(2_650, pausedAt = 2_250, complete = true)))
        val tickAt = 3_550L
        val hit = { take(turns.keyword(hitAt, Keyword.SendNow, replyPlaying = false)) }
        val tick = { take(turns.tick(tickAt)) }
        if (hitFirst) { hit(); tick() } else { tick(); hit() }
        return sent
    }

    @Test fun `a hit a millisecond before the wait ends confirms the phrase`() {
        // (The tick at 3550 can only come after it.)
        assertEquals(listOf("add eggs"), run(hitAt = 3_549, hitFirst = true))
    }

    @Test fun `a hit exactly when the wait ends does not confirm it, whichever comes first`() {
        assertEquals(listOf("add eggs send now"), run(hitAt = 3_550, hitFirst = false))
        assertEquals(listOf("add eggs send now"), run(hitAt = 3_550, hitFirst = true))
    }
}
