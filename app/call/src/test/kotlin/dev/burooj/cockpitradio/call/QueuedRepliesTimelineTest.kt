package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-342 (PR #34's follow-ups): what a reply that is already in, and waits its turn, goes through; and what a taken-back
 * line leaves behind.
 *
 * - N4: in push-to-talk, a queued reply waits while Burooj talks, instead of playing over him.
 * - N5: a backend restart does not turn a reply that is already in into "no answer".
 * - A watched turn whose send "failed" (the response was lost) still has its run stopped when the judge says the line was
 *   for the room, and its timing is not exported.
 */
class QueuedRepliesTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    private fun CallTimeline.spokenAt() = speaker.spoken.map { it.at to it.text }

    // N4 and the push-to-talk half of N5: Otto's first reply plays while his second waits.

    private val longReply = "This first reply goes on for a good while, so the next one has to wait."

    /** Two turns pressed and sent; Otto's second reply is in while his first is still playing. */
    private fun pushToTalkWithAReplyQueued(): CallTimeline = CallTimeline(CallEngine("call-1")).apply {
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) }
        backend.answers("otto", longReply, afterMs = 1_500)
        backend.answers("otto", "Second.", afterMs = 300)
        burooj.says("first question", fromMs = 1_100, toMs = 1_800)
        at(1_000) { CallEvent.TalkPressed(it) }
        at(1_900) { CallEvent.TalkReleased(it) }
        burooj.says("second question", fromMs = 3_100, toMs = 3_600)
        at(3_000) { CallEvent.TalkPressed(it) }
        at(3_700) { CallEvent.TalkReleased(it) }
    }

    @Test
    fun `a reply queued behind the playing one waits while Burooj talks, then plays`() {
        val call = pushToTalkWithAReplyQueued()
        // Talk pressed over the first reply (it is cut), the queued one is already in; he talks until 9.3 s.
        call.burooj.says("hold on", fromMs = 7_100, toMs = 7_600)
        call.at(7_000) { CallEvent.TalkPressed(it) }
        call.at(9_300) { CallEvent.TalkReleased(it) }

        call.run()

        val first = call.speaker.spoken.first { it.text == longReply }
        assertTrue("the first reply was playing when Talk was pressed at 7 s (it began at ${first.at})", first.at < 7_000)
        assertEquals("the first reply is cut at the press", listOf(7_000L), call.speaker.stoppedAt)
        val second = call.speaker.spoken.first { it.text == "Second." }
        assertTrue("the queued reply does not play while he talks (it began at ${second.at}, he talked from 7000 to 9300)",
            second.at >= 9_300)
        assertEquals("it is not dropped: it plays once, after the turn he said", 1, call.speaker.spoken.count { it.text == "Second." })
    }

    @Test
    fun `a reply that arrives while Burooj talks waits for him too`() {
        val call = CallTimeline(CallEngine("call-1")).apply { at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) } }
        call.backend.answers("otto", "Here you go.", afterMs = 3_000)
        call.burooj.says("first question", fromMs = 1_100, toMs = 1_800)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(1_900) { CallEvent.TalkReleased(it) }
        // The reply arrives about 5.3 s; he is talking again from 5 s to 8 s.
        call.burooj.says("one more thing", fromMs = 5_100, toMs = 7_800)
        call.at(5_000) { CallEvent.TalkPressed(it) }
        call.at(8_000) { CallEvent.TalkReleased(it) }

        call.run()

        val reply = call.speaker.spoken.single { it.text == "Here you go." }
        assertTrue("the reply began at ${reply.at}, while he talked until 8000", reply.at >= 8_000)
    }

    // N5

    @Test
    fun `a backend restart while a reply waits behind the playing one does not turn it into no answer`() {
        val call = pushToTalkWithAReplyQueued()
        call.at(6_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }

        call.run()

        assertTrue("the second reply was queued when the backend restarted at 6 s",
            call.speaker.spoken.first { it.text == longReply }.at < 6_000)
        assertTrue("no \"no answer\" for a reply that was in", call.actions.none { it.value is CallAction.NoAnswer })
        assertEquals("both replies are spoken, in order", listOf(longReply, "Second."), call.speaker.spoken.map { it.text })
    }

    @Test fun aRestartPreservesOnlyAnUndisputedDirectReply() {
        for (dispute in listOf(false, true)) for (end in listOf(false, true)) {
            val call = pushToTalkWithAReplyQueued()
            if (dispute) call.at(5_800) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_2", "other")) }
            call.at(6_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            call.at(6_100) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_2", "new")) }
            call.at(6_200) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_2", "new-msg", "Unrelated.", true)) }
            if (end) call.at(6_300) { CallEvent.EndRequested(it) }
            call.run()
            assertEquals(if (dispute || end) 0 else 1, call.speaker.spoken.count { it.text == "Second." })
            assertEquals(if (dispute) 0 else 1, call.transcript.count { it.text == "Second." })
            assertTrue(call.transcript.none { it.text == "Unrelated." })
            assertTrue(call.speaker.spoken.none { it.text == "Unrelated." })
            assertTrue(call.backend.stopped.isEmpty())
        }
    }

    @Test
    fun `a restart still turns a started turn whose reply is not in into no answer`() {
        val call = CallTimeline(CallEngine("call-1")).apply { at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) } }
        call.backend.ignores("otto")
        call.burooj.says("first question", fromMs = 1_100, toMs = 1_800)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(1_900) { CallEvent.TalkReleased(it) }
        call.at(3_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "old", "call-1-turn-1")) }
        call.at(6_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }

        call.run()

        assertEquals(listOf(6_000L), call.actions.filter { it.value is CallAction.NoAnswer }.map { it.at })
    }

    // The judge's chain on, as in FlowingTurnsOrderTimelineTest.

    private val door = "honey, can you grab the door"
    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)

    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    private fun judged(verdictMs: Long = 2_500) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(LineJudge(mapOf(door to toTheRoom)))
        judgeLatencyFor = { verdictMs }
        burooj.handsFree = true
        burooj.checksVoice = true
        // These turns must already be sent while the judge watches. Isolated never starts the rejected run.
        val settings = CallSettings(handsFree = true, gateQuietMs = 10_000, admission = Admission.Fast)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = true) }
        ticks(untilMs = 60_000)
    }

    @Test
    fun `a backend restart while a reply waits for the judge does not turn it into no answer`() {
        val call = judged()
        call.backend.answers("otto", "Two meetings and the dentist.", afterMs = 1_200)
        // Sent at once at 3.05 s; its reply is in at 4.3 s; the verdict ("for a bot") comes at 5.55 s.
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.at(5_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }

        call.run(untilMs = 20_000)

        assertEquals("sent before the restart and verdict", 3_050L, call.backend.received.single().at)
        assertTrue("no \"no answer\" for a reply that was in", call.actions.none { it.value is CallAction.NoAnswer })
        assertEquals("it is spoken once the judge has said it was for Otto", listOf("Two meetings and the dentist."), call.speaker.spoken.map { it.text })
        assertTrue("after the verdict at 5.55 s", call.speaker.spoken.single().at >= 5_550)
    }

    // A watched turn whose send "failed": the backend took it, but the response was lost, so the runtime reported a failure.

    private fun sendFailedButTheBackendRan(startedAt: Long?): CallTimeline = judged().apply {
        // The backend runs the turn (t_1) and says nothing more; the phone was told the send failed at 3.2 s.
        backend.ignores("otto")
        burooj.says(door, fromMs = 1_000, toMs = 2_500)
        at(3_200) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, "call-1-turn-1", "failure")) }
        startedAt?.let { at(it) { t -> CallEvent.Run(t, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) } }
    }

    @Test
    fun `a room line whose send failed after the backend ran it is stopped when its run has started before the verdict`() {
        val call = sendFailedButTheBackendRan(startedAt = 3_400)

        call.run(untilMs = 20_000)

        assertEquals("the verdict (for the room) at 5.55 s stops t_1's turn", listOf(5_550L to "call-1-turn-1"), call.backend.stopped)
    }

    @Test
    fun `a room line whose send failed after the backend ran it is stopped when its run starts after the verdict`() {
        val call = sendFailedButTheBackendRan(startedAt = 8_000)

        call.run(untilMs = 20_000)

        assertEquals("stopped when the id arrives", listOf(8_000L to "call-1-turn-1"), call.backend.stopped)
    }

    @Test
    fun `a room line is stopped when its run started before the failure report, the usual order`() {
        // The backend takes the turn and streams turn.started within a moment; the send's response is lost and reported
        // failed up to 60 s later (Opus on #53, B1).
        val call = sendFailedButTheBackendRan(startedAt = 3_100)

        call.run(untilMs = 20_000)

        assertEquals(listOf(5_550L to "call-1-turn-1"), call.backend.stopped)
    }

    // Round 1 of #53 (Opus): what a held reply does to the rest of the call.

    private fun pushToTalkWithAHeldReply(): CallTimeline = pushToTalkWithAReplyQueued().apply {
        // Talk pressed over the first reply at 7 s, with the second queued.
        at(7_000) { CallEvent.TalkPressed(it) }
    }

    @Test
    fun `a reply held while Talk is down does not stop a forgotten Talk from ending the call`() {
        val call = CallTimeline(CallEngine("call-1")).apply { at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) } }
        call.backend.answers("otto", "Here you go.", afterMs = 2_500)
        call.burooj.says("first question", fromMs = 1_100, toMs = 1_800)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(1_900) { CallEvent.TalkReleased(it) }
        // Talk pressed again at 4 s and never released; the reply comes in at about 5 s and is held.
        call.at(4_000) { CallEvent.TalkPressed(it) }
        call.ticks(untilMs = 2_000_000)

        call.run(untilMs = 2_000_000)

        assertEquals("the reply was held the whole time", emptyList<SpokenLine>(), call.speaker.spoken)
        val ends = call.actions.filter { it.value is CallAction.EndCall }
        assertEquals("the forgotten Talk ends the call once, 30 minutes after the press", listOf(4_000L + CallEngine.TALK_ON_CEILING_MS), ends.map { it.at })
        assertEquals(CallAction.EndCall(EndReason.Idle), ends.single().value)
    }

    @Test
    fun `a reply held for Talk plays when the call is switched to hands-free`() {
        val call = pushToTalkWithAHeldReply()
        call.at(8_000) { CallEvent.SettingsChanged(it, CallSettings(handsFree = true)) }

        call.run(untilMs = 30_000)

        val second = call.speaker.spoken.filter { it.text == "Second." }
        assertEquals("spoken once", 1, second.size)
        assertTrue("when the switch freed it (${second.single().at})", second.single().at in 8_000L..8_500L)
    }

    @Test
    fun `saying bye over a held reply ends the call and the engine says nothing after the end`() {
        val call = pushToTalkWithAHeldReply()
        call.burooj.says("bye", fromMs = 7_100, toMs = 7_500)
        call.at(8_000) { CallEvent.TalkReleased(it) }

        call.run(untilMs = 30_000)

        val afterEnd = call.actions.map { it.value }.dropWhile { it !is CallAction.EndCall }.drop(1)
        assertTrue("the call ended", call.actions.any { it.value is CallAction.EndCall })
        assertEquals("nothing after EndCall", emptyList<CallAction>(), afterEnd)
    }

    @Test
    fun `a taken-back line leaves no timing, but a failed turn the judge let through keeps its own`() {
        fun timings(call: CallTimeline) = call.actions.filter { it.value is CallAction.RecordTiming && (it.value as CallAction.RecordTiming).timing.clientTurnId == "call-1-turn-1" }

        val room = sendFailedButTheBackendRan(startedAt = null)
        room.run(untilMs = 20_000)
        assertEquals("the room line was never for a bot, so it has no timing", emptyList<Any>(), timings(room).map { it.value })
        assertTrue(room.actions.any { it.value is CallAction.TakeBackTurn })

        val bots = judged()
        bots.backend.ignores("otto")
        bots.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        bots.at(3_200) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, "call-1-turn-1", "failure")) }
        bots.run(untilMs = 20_000)
        val kept = timings(bots).map { (it.value as CallAction.RecordTiming).timing.outcome }
        assertEquals("a line for Otto that failed keeps its no-answer timing, once", listOf(TimingOutcome.NoAnswer), kept)
    }
}
