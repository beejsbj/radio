package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-298, PR #34 round 2 (Opus B1, B2, N1): the judge's verdicts are applied in the order Burooj said the lines, whatever
 * order they come back in; a line said while the bot is still working on one of the call's turns waits for the judge
 * (the gateway's interrupt mode would hand that turn over to it); and a reply never cuts another.
 *
 * The judge's chain is on: it answers each line as scripted, and lines it wasn't given as the phone's rules would.
 */
class FlowingTurnsOrderTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    private val door = "honey, can you grab the door"
    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)

    /** The room line's verdict takes [slowMs]; every other line's, [fastMs]. */
    private fun call(slowMs: Long = 2_500, fastMs: Long = 300) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(LineJudge(mapOf(door to toTheRoom)))
        judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == door) slowMs else fastMs }
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, gateQuietMs = 10_000), roster = roster, ownVoice = true) }
        ticks(untilMs = 60_000)
    }

    private fun CallTimeline.sent(): List<Pair<String, String>> = backend.received.map { it.botId to it.text }

    @Test
    fun `a later line's verdict that comes first waits for the room line's, so naming Rose keeps the gate open`() {
        val call = call()
        call.backend.answers("otto", "Sure.", afterMs = 1_200)
        call.backend.answers("rose", "Lentil soup.", afterMs = 1_200)
        call.backend.answers("rose", "Fruit salad.", afterMs = 1_200)
        // Sent at once at 3.05 s; its verdict ("for the room") comes at 5.55 s.
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        // Its segment at 5.05 s; it names Rose, so it waits; its verdict comes first, at 5.35 s.
        call.burooj.says("Rose, what's for dinner", fromMs = 3_500, toMs = 4_500)
        call.burooj.says("and for dessert", fromMs = 12_000, toMs = 13_000)

        // (Before the quiet after the last reply closes the gate, near 26 s.)
        call.run(untilMs = 20_000)

        assertEquals("the room line is taken back first; then Rose's line opens the gate again, and the follow-up goes to her",
            listOf("otto" to door, "rose" to "Rose, what's for dinner", "rose" to "and for dessert"), call.sent())
        assertEquals("Rose's turn went when the room line's verdict came", 5_550L, call.backend.received[1].at)
        assertEquals(listOf("Lentil soup.", "Fruit salad."), call.speaker.spoken.map { it.text })
        assertEquals(CallStatus(talking = true), call.engine.status)
    }

    @Test
    fun `a "bye" whose verdict comes first doesn't end the call ahead of an earlier room line`() {
        val call = call()
        call.backend.answers("otto", "Sure.", afterMs = 1_200)
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        // Meant for the person at the door, too; the judge, unsure, says it's for a bot, unnamed, at 4.85 s.
        call.burooj.says("okay bye", fromMs = 3_500, toMs = 4_000)

        call.run(untilMs = 30_000)

        assertTrue("the room line closed the gate first, so an unnamed \"bye\" doesn't end the call",
            call.actions.none { it.value is CallAction.EndCall })
        assertEquals(CallStatus(gateClosed = true), call.engine.status)
    }

    @Test
    fun `a line said while Otto is still working waits for the judge, so a room line never reaches him`() {
        val call = call(slowMs = 2_500, fastMs = 2_500)
        call.backend.answers("otto", "Three reports: sales up, costs flat, hiring paused.", afterMs = 8_000)
        // Sent at 3.05 s; Otto works on it until 11.07 s.
        call.burooj.says("summarise those reports", fromMs = 1_000, toMs = 2_500)
        // Said while he works: under the gateway's interrupt mode it would take his turn over. It waits instead.
        call.burooj.says(door, fromMs = 4_000, toMs = 5_500)

        call.run(untilMs = 30_000)

        assertEquals("the room line never leaves the phone but for the judge", listOf("otto" to "summarise those reports"), call.sent())
        assertEquals("Otto's answer to the real request is spoken", listOf("Three reports: sales up, costs flat, hiring paused."),
            call.speaker.spoken.map { it.text })
        assertTrue(call.backend.stopped.isEmpty())
    }

    @Test
    fun `a line said while Otto works on another goes when the judge says it's for him`() {
        val call = call(slowMs = 2_500, fastMs = 2_500)
        call.backend.answers("otto", "Three reports: sales up, costs flat, hiring paused.", afterMs = 8_000)
        call.backend.answers("otto", "Sent to the team.", afterMs = 1_200)
        call.burooj.says("summarise those reports", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("and send them to the team", fromMs = 4_000, toMs = 5_500)

        call.run(untilMs = 30_000)

        assertEquals("sent at its verdict, 2.5 s after it ended", 6_050L + 2_500, call.backend.received[1].at)
        assertEquals(listOf("summarise those reports", "and send them to the team"), call.sent().map { it.second })
    }

    @Test
    fun `a run that took over a later turn after a take-back is never spoken under the taken-back turn's ids`() {
        val call = call(slowMs = 2_500, fastMs = 2_500)
        // The room line's run is still going when Burooj's next line reaches Otto: the gateway hands it over, and the
        // answer comes back under the room line's turn. The later turn never starts on its own.
        call.backend.ignores("otto")
        call.backend.ignores("otto")
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Otto, set a timer for ten minutes", fromMs = 3_200, toMs = 4_500)
        call.at(9_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_9", "Timer set for ten minutes.", complete = true)) }
        call.at(9_020) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", "call-1-turn-1", "success")) }

        call.run(untilMs = 40_000)

        assertEquals("the room line is taken back at its verdict", listOf(5_550L to "call-1-turn-1"), call.backend.stopped)
        assertEquals("the named line waited for its own verdict, after the room line's", 7_550L, call.backend.received[1].at)
        assertEquals("nothing is spoken as an answer it may not be", emptyList<SpokenLine>(), call.speaker.spoken)
        assertTrue("the named line goes unanswered by voice", call.actions.any { (it.value as? CallAction.NoAnswer)?.clientTurnId == "call-1-turn-2" })
    }

    @Test
    fun `a reply that comes while another plays waits for it instead of cutting it`() {
        val call = call(slowMs = 300, fastMs = 300)
        // Otto's reply is in at 7.07 s, while Rose's plays (about 6.0 s to 8.6 s).
        call.backend.answers("otto", "Ten minutes, starting now.", afterMs = 4_000)
        call.backend.answers("rose", "Lentil soup, and there's bread.", afterMs = 200)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Rose, what's for dinner", fromMs = 3_500, toMs = 4_500)

        call.run(untilMs = 30_000)

        assertEquals("neither is cut", emptyList<Long>(), call.speaker.stoppedAt)
        val rosePlays = call.speaker.spoken.single { it.text.startsWith("Lentil") }
        val ottoPlays = call.speaker.spoken.single { it.text.startsWith("Ten minutes") }
        assertTrue("Otto's reply starts after Rose's has ended (${ottoPlays.at} ms)",
            ottoPlays.at >= rosePlays.at + rosePlays.text.length * 60)
    }
}
