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

    @Test fun `a hit a millisecond after the wait ends arrives after the tick that sent the turn`() {
        // The tick at 3550 sent "add eggs send now": the phrase went unconfirmed, so it was Burooj's
        // words. The hit at 3551 is for a turn that has ended and is dropped.
        assertEquals(listOf("add eggs send now"), run(hitAt = 3_551, hitFirst = false))
    }

    // T-259 (Hydrogen and Opus, PR #30): a "send now" heard after the wait, while the turn is still
    // open, acts, and its words come off the text like a confirmed one's.

    /** The same stretch, but the turn model calls it unfinished, so only the late hit can end the turn. */
    private fun openTurn(transcript: String, hitAt: Long): List<String> {
        val turns = HandsFreeTurns(settings)
        val sent = mutableListOf<String>()
        fun take(step: HandsFreeTurns.Step) { step.turn?.let { sent += it } }
        take(turns.speechStarted(1_000, replyPlaying = false))
        take(turns.segment(CallEvent.SpeechSegment(2_550, 1_000, 2_250, transcript)))
        take(turns.verdict(CallEvent.TurnModelVerdict(2_650, pausedAt = 2_250, complete = false)))
        take(turns.tick(3_600)) // the wait is over: the phrase stays Burooj's words, the turn stays open
        assertEquals("the turn is still open", emptyList<String>(), sent)
        take(turns.keyword(hitAt, Keyword.SendNow, replyPlaying = false))
        return sent
    }

    @Test fun `a late send now ends the turn and its words don't go to the bot`() {
        assertEquals(listOf("add eggs"), openTurn("add eggs send now", hitAt = 3_700))
    }

    @Test fun `a late send now the transcript missed ends the turn with the words as they were`() {
        assertEquals(listOf("add eggs"), openTurn("add eggs", hitAt = 3_700))
    }

    // T-259 round 2 (Opus, PR #34): the late hit still ends the turn, but only one that comes soon
    // after the phrase was heard takes the words off; a stray hit 2.75 s later can't be told from
    // another phrase, so the words stay as Burooj said them.
    @Test fun `a send now that comes long after still ends the turn but leaves the words`() {
        assertEquals(listOf("add eggs send now"), openTurn("add eggs send now", hitAt = 2_550 + 2_750))
    }

    @Test fun `a send now two seconds after the words arrived still takes them off`() {
        assertEquals(listOf("add eggs"), openTurn("add eggs send now", hitAt = 2_550 + HandsFreeTurns.LATE_HIT_MS - 1))
    }
}
