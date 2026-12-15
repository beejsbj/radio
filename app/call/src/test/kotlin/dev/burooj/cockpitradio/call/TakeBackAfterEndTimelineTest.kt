package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-354 (T-342 N2 and R1): End stays instant, and a take-back still gets its stop. A stop waiting for its turn's id, and a
 * verdict not yet in, outlive the call for a bounded time ([TakeBackWatch]); they play nothing and keep no words.
 */
class TakeBackAfterEndTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)
    private val door = "honey, can you grab the door"
    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)

    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    /** The judge's chain on; every verdict takes [verdictMs]; the door line is for the room. */
    private fun call(verdictMs: Long = 2_500) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(LineJudge(mapOf(door to toTheRoom)))
        judgeLatencyFor = { verdictMs }
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, gateQuietMs = 10_000), roster = roster, ownVoice = true) }
        ticks(untilMs = 60_000)
    }

    private fun CallTimeline.end(ms: Long) = at(ms) { CallEvent.EndRequested(it) }

    private fun CallTimeline.turnStarts(ms: Long) =
        at(ms) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) }

    @Test
    fun `a stop waiting for its turn's id is sent when the turn starts after the call has ended`() {
        val call = call()
        call.backend.ignores("otto")
        // Sent at 3.05 s; the room verdict at 5.55 s takes it back before it started; the call ends at 6 s; it starts at 9 s.
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.end(6_000)
        call.turnStarts(9_000)

        call.run(untilMs = 30_000)

        assertTrue("the call ended", call.actions.any { it.value is CallAction.EndCall })
        assertEquals("stopped the moment its id came, 3 s after the end", listOf(9_000L to "call-1-turn-1"), call.backend.stopped)
        assertTrue("the end asked the app to keep following Otto's stream",
            call.actions.any { (it.value as? CallAction.FollowAfterEnd)?.bots == listOf(otto) })
    }

    @Test
    fun `a verdict still pending at the end is asked again, and a room verdict stops the run`() {
        val call = call()
        call.backend.answers("otto", "Sure.", afterMs = 8_000)
        // Sent at 3.05 s and started at 3.13 s; the call ends at 4 s, before its verdict (due 5.55 s).
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.end(4_000)

        call.run(untilMs = 30_000)

        assertEquals("the verdict asked for again at the end comes 2.5 s later: for the room, so the run stops",
            listOf(6_500L to "call-1-turn-1"), call.backend.stopped)
        assertEquals("Otto's reply is never spoken", emptyList<SpokenLine>(), call.speaker.spoken)
    }

    @Test
    fun `a verdict that says the line was for Otto stops nothing`() {
        val call = call()
        call.backend.answers("otto", "Two meetings and the dentist.", afterMs = 8_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.end(4_000)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<Pair<Long, String>>(), call.backend.stopped)
    }

    @Test
    fun `the watch gives up at its limit, says so once, and stops nothing after it`() {
        val call = call()
        call.backend.ignores("otto")
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.end(6_000)
        // The id comes after the limit (60 s from the end).
        call.turnStarts(70_000)

        call.run(untilMs = 100_000)

        assertEquals("one wordless line at the limit", listOf(66_000L to CallAction.GaveUpStopping(1)),
            call.actions.filter { it.value is CallAction.GaveUpStopping }.map { it.at to it.value })
        assertEquals(emptyList<Pair<Long, String>>(), call.backend.stopped)
    }

    @Test
    fun `a call that ends with nothing to stop starts no watch`() {
        val call = call()
        call.backend.answers("otto", "Two meetings and the dentist.", afterMs = 1_200)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.end(20_000)

        call.run(untilMs = 100_000)

        val ended = call.actions.indexOfFirst { it.value is CallAction.EndCall }
        assertTrue(ended >= 0)
        assertEquals("nothing after the end", emptyList<CallAction>(), call.actions.drop(ended + 1).map { it.value })
        assertFalse(call.engine.watching)
    }
}
