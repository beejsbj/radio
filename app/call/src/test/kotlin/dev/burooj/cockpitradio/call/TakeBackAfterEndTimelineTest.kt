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
        // And the watch did ask: with no watch at all this would pass too (Sonnet on #54).
        val ended = call.actions.indexOfFirst { it.value is CallAction.EndCall }
        assertTrue("the verdict lost with the call was asked again after the end",
            call.actions.drop(ended + 1).any { (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.Addressed })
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

    // Round 1 of #54 (Opus and Sonnet).

    @Test
    fun `two verdicts pending at the end are applied in the order the lines were said, whichever the judge answers first`() {
        val call = call(verdictMs = 0).apply {
            // The first line's verdict is slow (3 s), the second's quick (0.5 s): the room verdict comes back first.
            judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == door) 500L else 3_000L }
        }
        call.backend.answers("otto", "Two meetings and the dentist.", afterMs = 1_200)
        call.backend.answers("otto", "Sure.", afterMs = 20_000)
        // L1 is sent at 3.05 s and its reply is in at 4.3 s (parked for the verdict), so L2 goes at once at about 5.5 s.
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(door, fromMs = 4_500, toMs = 5_000)
        call.end(6_000)

        call.run(untilMs = 30_000)

        assertEquals("both lines went to Otto", listOf("what's on today", door), call.backend.received.map { it.text })
        assertEquals("only the room line's run is stopped, and not before the earlier verdict is in (6 s + 3 s)",
            listOf(9_000L to "call-1-turn-2"), call.backend.stopped)
    }

    @Test
    fun `a turn whose id the call kept after forgetting it is stopped by a verdict that comes after the end`() {
        val call = call()
        call.backend.ignores("otto")
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        // Started at 3.1 s, its send reported failed at 3.2 s (the call forgets it, keeping the id), the end at 4 s.
        call.turnStarts(3_100)
        call.at(3_200) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, "call-1-turn-1", "failure")) }
        call.end(4_000)

        call.run(untilMs = 30_000)

        assertEquals("the re-asked verdict comes 2.5 s after the end, and the run is stopped at once",
            listOf(6_500L to "call-1-turn-1"), call.backend.stopped)
    }

    @Test
    fun `a send that never reached the backend leaves nothing to watch`() {
        val call = call()
        call.backend.refuses("otto")
        // The send fails at once (no run, no id, and none to come); the room verdict at 5.55 s takes the line back.
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.end(6_000)

        call.run(untilMs = 100_000)

        val ended = call.actions.indexOfFirst { it.value is CallAction.EndCall }
        assertTrue(ended >= 0)
        assertEquals("no follow, no tick, no give-up line", emptyList<CallAction>(), call.actions.drop(ended + 1).map { it.value })
        assertFalse(call.engine.watching)
    }

    // Round 2 of #54 (Sonnet and Opus on d60982a4): End applies a room verdict before an earlier line's re-ask.

    /** Line [first] is for Otto and its verdict is slow; [door] is for the room and its verdict is quick. */
    private fun twoLines(firstVerdictMs: Long, endMs: Long, ottoRepliesAfterMs: Long): CallTimeline = call(verdictMs = 0).apply {
        judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == door) 500L else firstVerdictMs }
        backend.answers("otto", "Two meetings and the dentist.", afterMs = ottoRepliesAfterMs)
        backend.answers("otto", "Sure.", afterMs = 20_000)
        burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        burooj.says(door, fromMs = 4_500, toMs = 5_000)
        end(endMs)
    }

    @Test
    fun `the room line's verdict applied at the end does not stop Otto's earlier line (sent and watched)`() {
        // Sonnet's repro: L1 is sent at 3.05 s with its verdict due at 8 s; its reply (1.2 s) is parked, so L2 goes at once.
        // L2's verdict (room) is in at the end, 7 s; L1's is not. Only L2's run may be stopped.
        val call = twoLines(firstVerdictMs = 5_000, endMs = 7_000, ottoRepliesAfterMs = 1_200)

        call.run(untilMs = 60_000)

        assertEquals("both went to Otto", listOf("what's on today", door), call.backend.received.map { it.text })
        assertEquals("L2's run, at the end; L1's re-asked verdict is for Otto, so it stays",
            listOf(7_000L to "call-1-turn-2"), call.backend.stopped)
    }

    @Test
    fun `the room line's verdict applied at the end does not stop Otto's earlier line (second case, a slower verdict)`() {
        // Opus's repro: L1's verdict is 10 s.
        val call = twoLines(firstVerdictMs = 10_000, endMs = 6_500, ottoRepliesAfterMs = 1_200)

        call.run(untilMs = 60_000)

        assertEquals(listOf(6_500L to "call-1-turn-2"), call.backend.stopped)
    }

    @Test
    fun `the room line's verdict applied at the end does not stop Otto's earlier line (the room line held)`() {
        // Opus's repro: Otto has not answered L1 (20 s), so L2 waits, held, behind it. Its verdict (room) is in at the end
        // and the end drops it; L1's re-asked verdict is for Otto, and its run stays.
        val call = twoLines(firstVerdictMs = 10_000, endMs = 6_500, ottoRepliesAfterMs = 20_000)

        call.run(untilMs = 60_000)

        assertEquals("only L1 went, and nothing is stopped", listOf("what's on today"), call.backend.received.map { it.text })
        assertEquals(emptyList<Pair<Long, String>>(), call.backend.stopped)
    }

    @Test
    fun `an id that arrives at the limit, before the watch's own tick, stops nothing and gives up`() {
        val call = call()
        call.backend.ignores("otto")
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.end(6_000)
        // At exactly the limit (6 s + 60 s), scheduled before the end's own tick, so it comes first.
        call.turnStarts(66_000)

        call.run(untilMs = 100_000)

        assertEquals(emptyList<Pair<Long, String>>(), call.backend.stopped)
        assertEquals("gave up once, wordlessly", listOf(66_000L to CallAction.GaveUpStopping(1)),
            call.actions.filter { it.value is CallAction.GaveUpStopping }.map { it.at to it.value })
    }

    // Round 3 of #54 (Opus 6359932968 and Sonnet 6359977997 at 7746b15): an answered line between two pending lines.

    /**
     * Three lines go to Otto at once, his replies 0.3 s each; the quick line's verdict (0.3 s) is held behind the first's
     * (3.9 s), and the third's takes 3.9 s. [endMs] null: the call does not end. Returns the stops' turn ids.
     */
    private fun threeLines(first: String, second: String, third: String, endMs: Long?, firstEnd: Long = 2_000): List<String> {
        val call = call(verdictMs = 0).apply {
            judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == second) 300L else 3_900L }
        }
        repeat(3) { call.backend.answers("otto", "Right.", afterMs = 300) }
        call.burooj.says(first, fromMs = firstEnd - 1_000, toMs = firstEnd)
        call.burooj.says(second, fromMs = 2_800, toMs = 3_200)
        call.burooj.says(third, fromMs = 4_300, toMs = 4_600)
        if (endMs != null) call.end(endMs)
        call.run(untilMs = 60_000)
        assertEquals("each line sent once", listOf(first, second, third), call.backend.received.map { it.text })
        val reAsked = call.actions.dropWhile { it.value !is CallAction.EndCall }.mapNotNull {
            ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript
        }
        assertEquals("only the pending lines are asked again",
            if (endMs == null || endMs >= 9_500) emptyList() else listOf(first, third), reAsked)
        return call.backend.stopped.map { it.second }
    }

    private val named = "Otto, what's the weather"
    private val unnamed = "and tomorrow"

    @Test
    fun `a named line answered between two pending lines still opens the gate for the third (Opus's case)`() {
        // L1 is for the room (closes the gate), L2 names Otto (opens it), L3 is unnamed and goes through.
        val without = threeLines(door, named, unnamed, endMs = null)
        val withEnd = threeLines(door, named, unnamed, endMs = 5_600)

        assertEquals("in the call only the room line's run is stopped", listOf("call-1-turn-1"), without)
        assertEquals("the end changes nothing about it", without, withEnd)
    }

    @Test
    fun `ending before the last id keeps the unnamed request too (Sonnet's case)`() {
        fun stops(endMs: Long) = threeLines(door, "Otto, what's on today", "and the weather", endMs, firstEnd = 1_200)
        val late = stops(9_500)
        assertEquals(listOf("call-1-turn-1"), late)
        assertEquals(late, stops(5_200))
    }

    @Test
    fun `an answered room line between two pending lines closes the gate for the third, as it did in the call`() {
        // The other order: L1 and L3 are for Otto, unnamed; L2, answered, is for the room. In the call L2 closes the gate, so
        // L3 is taken back too. With the end the stops are the same, not fewer.
        val without = threeLines("what's on today", door, unnamed, endMs = null)
        val withEnd = threeLines("what's on today", door, unnamed, endMs = 5_600)

        assertEquals(listOf("call-1-turn-2", "call-1-turn-3"), without)
        assertEquals(without, withEnd)
    }
}
