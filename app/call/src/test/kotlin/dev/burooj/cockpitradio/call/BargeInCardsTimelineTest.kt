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
}
