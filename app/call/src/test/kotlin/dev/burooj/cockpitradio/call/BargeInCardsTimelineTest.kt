package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-217 with T-218's spoken cards (PR #42 round 3): Burooj says "stop" over a card being read out in a hands-free call.
 * The reading ends, and the card is left on the phone: it isn't read again, and what he said with the stop answers
 * nothing. Synthetic bot and card only.
 */
class BargeInCardsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private val asked = "Otto wants to add 'buy cat food' to tududi. Yes or no?"
    private val toldOnly = "Otto wants to add 'buy cat food' to tududi. Approve it on the phone."

    /** A hands-free call; the card comes at 2 s and is read from 2 s, its audio from 2.3 s. */
    private fun call(startedLocked: Boolean) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain = null)
        burooj.handsFree = true
        val settings = CallSettings(handsFree = true, gateQuietMs = 10_000, bargeIn = BargeInStyle.DuckThenJudge)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto), startedLocked = startedLocked) }
        ticks(untilMs = 40_000)
        at(2_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
    }

    private fun CallTimeline.spoken() = speaker.spoken.map { it.text }

    @Test
    fun `"stop" over a card's reading ends it, and the card is left on the phone, not read again`() {
        val call = call(startedLocked = false)
        call.burooj.says("stop", fromMs = 3_000, toMs = 3_300)

        call.run(untilMs = 40_000)

        assertEquals("cut when the rules answered", listOf(4_250L), call.speaker.stoppedAt)
        assertEquals("read once, and nothing said after it", listOf(asked), call.spoken())
        assertEquals("not answered", emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("nothing sent", emptyList<String>(), call.backend.received.map { it.text })
    }

    @Test
    fun `"stop, yes" over a card's reading answers nothing, and the yes goes to no one`() {
        // Begun over the reading, so not an answer to a card he didn't hear whole; and kept from the bot, as T-345 keeps
        // a yes begun after a cut reading.
        val call = call(startedLocked = false)
        call.burooj.says("stop, yes", fromMs = 3_000, toMs = 3_600)

        call.run(untilMs = 40_000)

        assertEquals(listOf(4_550L), call.speaker.stoppedAt)
        assertEquals(listOf(asked), call.spoken())
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(emptyList<String>(), call.backend.received.map { it.text })
    }

    @Test
    fun `"stop" with a request over a card's reading sends the request to the bot`() {
        val call = call(startedLocked = false)
        call.burooj.says("stop, what's on my list today", fromMs = 3_000, toMs = 4_200)

        call.run(untilMs = 40_000)

        assertEquals(listOf(5_150L), call.speaker.stoppedAt)
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(listOf("what's on my list today"), call.backend.received.map { it.text })
    }

    @Test
    fun `"stop, yes" over a card that can't be answered by voice goes to the bot as an ordinary turn`() {
        // Pinned (Opus round 2, item 4): the call started locked, so the card is only told. Speech over its reading
        // reaches the bot as ordinary words; a spoken line is never a gateway control (#39), so it approves nothing.
        val call = call(startedLocked = true)
        call.burooj.says("stop, yes", fromMs = 3_000, toMs = 3_600)

        call.run(untilMs = 40_000)

        assertEquals(listOf(4_550L), call.speaker.stoppedAt)
        assertEquals(listOf(toldOnly), call.spoken().take(1))
        assertEquals("never an answer to the card", emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("an ordinary turn", listOf("yes"), call.backend.received.map { it.text })
        assertTrue("never read again", call.spoken().count { it == toldOnly } == 1)
    }

    // Round 4 (PR #42): a stop's mark on the card lasts for the stop's own stretch only, and a stop ends readings.

    @Test
    fun `after a bare "stop" over a card, a later yes or no is an ordinary turn for the bot`() {
        // Opus's round-4 blocker: the mark outlived the stop, and swallowed his next yes or no, whenever it came.
        // The card is on the phone now, so a later yes is what it would be with no card being asked: a turn for the bot.
        for ((said, fromMs) in listOf("yes" to 7_000L, "yes" to 9_000L, "no" to 7_000L, "what's on my list today" to 7_000L)) {
            val call = call(startedLocked = false)
            call.burooj.says("stop", fromMs = 3_000, toMs = 3_300)
            call.burooj.says(said, fromMs = fromMs, toMs = fromMs + 300)

            call.run(untilMs = 40_000)

            assertEquals("$said at $fromMs", listOf(4_250L), call.speaker.stoppedAt)
            assertEquals("$said at $fromMs", emptyList<CallAction>(), call.backend.cardAnswers)
            assertEquals("$said at $fromMs", listOf(said), call.backend.received.map { it.text })
        }
    }

    private val second = "Otto wants to add 'buy milk' to tududi. Yes or no?"

    private fun CallTimeline.secondCard() =
        at(2_100) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_2", "add 'buy milk' to tududi")) }

    @Test
    fun `"stop, yes" over a card with a second one waiting goes to no one, and the second waits for a gap`() {
        // Opus's round-3 item 4: the second card was asked the moment the first was stopped, and took the yes from it.
        val call = call(startedLocked = false).apply { secondCard() }
        call.burooj.says("stop, yes", fromMs = 3_000, toMs = 3_600)

        call.run(untilMs = 40_000)

        assertEquals(listOf(4_550L), call.speaker.stoppedAt)
        assertEquals("answers neither card", emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("and reaches no bot", emptyList<String>(), call.backend.received.map { it.text })
        val read = call.speaker.spoken.single { it.text == second }.at
        assertTrue("the second card read at $read, not before the stop's hold", read >= 4_550 + SpokenApprovals.STOP_HOLD_MS)
    }

    @Test
    fun `after a stop, the next card waits until his turns have left a gap`() {
        val call = call(startedLocked = false).apply { secondCard() }
        call.burooj.says("stop", fromMs = 3_000, toMs = 3_300)
        call.burooj.says("what's on my list today", fromMs = 7_000, toMs = 8_200)

        call.run(untilMs = 40_000)

        val sent = call.backend.received.single().at
        val read = call.speaker.spoken.single { it.text == second }.at
        assertTrue("read at $read, after his turn at $sent and the hold", read >= sent + SpokenApprovals.STOP_HOLD_MS)
    }

    // The mark goes with its card: a closed card, or one whose bot restarted, isn't the stop's to answer for.

    private fun cardsAlone(): Pair<SpokenApprovals, String> {
        var said = 0
        val cards = SpokenApprovals("call-1", object : SpokenApprovals.Mouth {
            override fun say(at: Long, bot: CallBot, text: String, reading: Boolean) = listOf<CallAction>(CallAction.Speak("say-${++said}", text, bot.voice))
            override fun cue(cue: Cue) = emptyList<CallAction>()
        }).apply { startedLocked = false }
        cards.requested(1_000, otto, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi"))
        val id = cards.quiet(1_000).filterIsInstance<CallAction.Speak>().single().utteranceId
        cards.playback(1_300, id, PlaybackState.Started)
        cards.stopped(2_000, id, stretchFrom = 1_500)
        return cards to id
    }

    @Test
    fun `the stop's mark goes when its card closes`() {
        val (cards) = cardsAlone()
        cards.closed(2_100, "otto", "a_1", answer = "once")
        assertEquals("the card is gone: an ordinary turn", null, cards.heard(2_200, "yes", spokenFrom = 1_500))
    }

    @Test
    fun `the stop's mark goes when its bot restarts`() {
        val (cards) = cardsAlone()
        cards.restarted(2_100, "otto")
        assertEquals(null, cards.heard(2_200, "yes", spokenFrom = 1_500))
    }

    @Test
    fun `the stop's own words are still kept from the bot while its card is open`() {
        val (cards) = cardsAlone()
        assertEquals(emptyList<CallAction>(), cards.heard(2_200, "yes", spokenFrom = 1_500))
    }

    // T-355 (CodeRabbit on #42; Opus's round-4 items 1 and 2): the hold after a stop.

    @Test
    fun `a turn that crosses the hold's end renews it`() {
        // Item 4: the stop's hold ends at 14.25 s; his turn runs from 13 s to 16 s.
        val call = call(startedLocked = false).apply { secondCard() }
        call.burooj.says("stop", fromMs = 3_000, toMs = 3_300)
        call.burooj.says("what's on my list today and tomorrow", fromMs = 13_000, toMs = 16_000)
        call.ticks(untilMs = 60_000)

        call.run(untilMs = 60_000)

        val sent = call.backend.received.single().at
        val read = call.speaker.spoken.single { it.text == second }.at
        assertTrue("read at $read, after his turn at $sent and the hold", read >= sent + SpokenApprovals.STOP_HOLD_MS)
    }

    @Test
    fun `a stopped card that is only told holds the next one too`() {
        // Item 5: in a call started locked, cards are only told; stopping one still holds the next.
        val call = call(startedLocked = true).apply { secondCard() }
        call.burooj.says("stop", fromMs = 3_000, toMs = 3_300)

        call.run(untilMs = 40_000)

        val cut = call.speaker.stoppedAt.single()
        val read = call.speaker.spoken.single { it.text == "Otto wants to add 'buy milk' to tududi. Approve it on the phone." }.at
        assertTrue("the second card told at $read, the stop at $cut", read >= cut + SpokenApprovals.STOP_HOLD_MS)
    }

    @Test
    fun `a talkative call still reads the card a minute after the stop`() {
        // Item 6: each turn of his renews the hold, but not past 60 s from the stop.
        val call = call(startedLocked = false).apply { secondCard() }
        call.burooj.says("stop", fromMs = 3_000, toMs = 3_300)
        for (from in 8_000L..96_000L step 8_000L) call.burooj.says("what's on my list", fromMs = from, toMs = from + 1_200)
        call.ticks(untilMs = 120_000)

        call.run(untilMs = 120_000)

        val read = call.speaker.spoken.first { it.text == second }.at
        assertTrue("read at $read, the stop at 4.25 s", read in 64_250L..72_000L)
    }
}
