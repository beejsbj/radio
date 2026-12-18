package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The merge of T-225 (live mode, #36) into T-298 (flowing turns, #34), as timelines (seam 1).
 *
 * T-298 sends a line that names no bot at once and takes it back if the judge says it was meant for the room. That
 * only means something where the line goes to the bot: a run can be stopped, a live voice's words can't. So the
 * send-at-once and the take-back apply in direct mode, a call that fell back to it included. In a live call every
 * line with the own-voice gate waits for the judge before it reaches the live voice, as T-225 has it, and the bot is
 * sent nothing but the engine's hand-off of an ask (T-226), decided after the judge's verdict. Live turns so never
 * take the take-back path: there is never a run sent at once to stop.
 *
 * Same call in each test: hands-free, Burooj's voice enrolled, the judge's chain answering [JUDGE_MS] after it is
 * asked, and [Admission.Fast], T-298's path: under the default, [Admission.Isolated] (T-312), a direct call's unnamed
 * line waits for the verdict instead ([AsidesTimelineTest]). A line said from 1.0 s to 2.5 s ends at [endsAt].
 */
class LiveDirectSplitTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        val asked = mutableListOf<String>()
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            asked += q.transcript
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)
    private val roomLine = "honey, can you grab the door"

    private fun call(mode: CallMode, judge: Judge = LineJudge()) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        judgeLatencyMs = JUDGE_MS
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) {
            CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true, gateQuietMs = 30_000, admission = Admission.Fast),
                roster = roster, ownVoice = true)
        }
        ticks(untilMs = 60_000)
    }

    private val endsAt = 3_050L

    @Test fun aCueEchoCannotBecomeWorkWhileWaitingForAnAddress() =
        checkFallback("Rose, add milk", echo = true)

    @Test fun aWithdrawalCannotBecomeWorkWhileWaitingForAnAddress() =
        checkFallback("Rose, add milk. Never mind.", echo = false)

    @Test fun aLateLiveAskStillWaitsForAdmissionBeforeItsOnlySend() {
        val words = "Otto, add milk"
        for (placed in listOf(false, true)) {
            val judge = LineJudge(mapOf(words to if (placed) JudgeAnswer.Addressed("otto") else toTheRoom))
            val call = call(CallMode.Live, judge)
            call.burooj.says(words, 1_000, 2_500)
            call.at(endsAt - 300) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.run(14_000)
            assertEquals(listOf(words), judge.asked)
            assertEquals(if (placed) listOf(endsAt + JUDGE_MS) else emptyList(),
                call.actions.filter { it.value is CallAction.StartHandOff }.map { it.at })
            assertEquals(if (placed) listOf(words) else emptyList(), call.backend.received.map { it.text })
            assertTrue(call.botSends().isEmpty() && call.takeBacks().isEmpty() && call.liveVoice.received.isEmpty())
        }
    }

    private fun checkFallback(words: String, echo: Boolean) {
        // Lose Live during judgment, after judgment and during recognition respectively.
        for (loss in listOf(endsAt + 200, endsAt + JUDGE_MS + 200, endsAt - 300)) {
            val judge = LineJudge(mapOf(words to JudgeAnswer.Addressed("rose")))
            val call = call(CallMode.Live, judge)
            call.liveVoice.ignores()
            if (echo) {
                call.at(900) { CallEvent.CueSounding(it, true, "Working.") }
                call.at(2_600) { CallEvent.CueSounding(it, false, "Working.") }
            }
            call.burooj.says(words, 1_000, 2_500)
            call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.run(14_000)
            assertTrue("no fallback at $loss", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            if (loss > endsAt) assertEquals(listOf(words), judge.asked)
            assertTrue("loss=$loss: ${call.backend.received}", call.backend.received.isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.StartHandOff || it.value is CallAction.SendVoiceTurn })
        }
    }

    private fun CallTimeline.botSends(): List<Long> = actions.filter { it.value is CallAction.SendVoiceTurn }.map { it.at }
    private fun CallTimeline.takeBacks(): List<CallAction> =
        actions.map { it.value }.filter { it is CallAction.TakeBackTurn || it is CallAction.StopBotTurn }

    // Where T-298's split meets T-226's decision (PR #45, merge of #34): the judge's verdict on whom a line is for comes
    // first, then the engine decides whether it is a job, before the live voice hears it. An ask is passed on as the
    // engine's one hand-off, never as a turn sent at once, so there is nothing for a take-back to stop.
    @Test
    fun `live - an unnamed ask goes to the live voice after the judge, to be asked about, and nothing is sent or taken back`() {
        val judge = LineJudge()
        val call = call(CallMode.Live, judge)
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals("the live voice has it once the judge says it's for a bot",
            listOf(endsAt + JUDGE_MS to "set a timer for ten minutes"), call.liveVoice.received)
        assertEquals("the judge is asked whom it is for, once; whether it is a job is the phone's rules'",
            listOf("set a timer for ten minutes"), judge.asked)
        // PR #45 round 4: a line that names no bot is asked about first; his yes would start its run.
        assertTrue("nothing reaches the bot", call.backend.received.isEmpty())
        assertTrue("never a turn sent at once", call.botSends().isEmpty())
        assertEquals("no provider note for the offer", null, call.liveVoice.notes.single())
        val offered = call.actions.map { it.value }.filterIsInstance<CallAction.SendToLiveVoice>().single()
        assertEquals("Want me to pass that to Otto?", offered.route.question)
        assertTrue("no take-back", call.takeBacks().isEmpty() && call.backend.stopped.isEmpty())
        assertEquals("the line stays in the transcript", 1, call.transcript.count { it.text == "set a timer for ten minutes" })
    }

    @Test
    fun `live - a line for the room that sounds like an ask is dropped before the engine decides, so starts no run`() {
        val roomAsk = "honey, can you add milk to the list"
        val call = call(CallMode.Live, LineJudge(mapOf(roomAsk to toTheRoom)))
        call.liveVoice.answers("Sure.")
        call.burooj.says(roomAsk, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals("the rules alone would ask about it (names no bot, round 4)", AskVerdict.Unsure, AskOrChangeRules.decide(roomAsk, listOf("Otto", "Rose")))
        assertTrue("the live voice never heard it", call.liveVoice.received.isEmpty())
        assertTrue("no hand-off", call.backend.received.isEmpty() && call.actions.none { it.value is CallAction.StartHandOff })
        assertTrue("nothing to take back", call.takeBacks().isEmpty())
    }

    @Test
    fun `live - a line for the room reaches neither the live voice nor the bot`() {
        val call = call(CallMode.Live, LineJudge(mapOf(roomLine to toTheRoom)))
        call.liveVoice.answers("Sure.")
        call.burooj.says(roomLine, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertTrue("the live voice never heard it", call.liveVoice.received.isEmpty())
        assertTrue("no bot run", call.backend.received.isEmpty())
        assertTrue("nothing to take back", call.takeBacks().isEmpty())
        assertTrue(call.transcript.none { it.text == roomLine })
    }

    @Test
    fun `direct - the same unnamed line is sent at once, and a line for the room is taken back`() {
        val call = call(CallMode.Direct, LineJudge(mapOf(roomLine to toTheRoom)))
        call.backend.answers("otto", "Ten minutes, starting now.", afterMs = 4_000)
        call.backend.answers("otto", "Sure, opening it.", afterMs = 1_200)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(roomLine, fromMs = 12_000, toMs = 13_500)

        call.run(untilMs = 30_000)

        assertEquals("each sent the moment it ends, before the judge answers", listOf(endsAt, 14_050L), call.botSends())
        assertEquals("the room line's run is stopped when the judge answers", listOf(14_050L + JUDGE_MS), call.backend.stopped.map { it.first })
        assertEquals(listOf("Ten minutes, starting now."), call.speaker.spoken.map { it.text })
        assertTrue(call.liveVoice.received.isEmpty())
    }

    @Test
    fun `after a fallback to direct mode, a line is sent at once and taken back as in direct mode`() {
        val call = call(CallMode.Live, LineJudge(mapOf(roomLine to toTheRoom)))
        // The provider refuses as the call starts: the call is in direct mode before Burooj speaks.
        call.at(1) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Key)) }
        call.backend.answers("otto", "Sure, opening it.", afterMs = 1_200)
        call.burooj.says(roomLine, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals(CallAction.SwitchMode(CallMode.Direct), call.actions.single { it.value is CallAction.SwitchMode }.value)
        assertEquals("sent at once", listOf(endsAt), call.botSends())
        assertEquals("and taken back", listOf(endsAt + JUDGE_MS), call.backend.stopped.map { it.first })
        assertTrue(call.liveVoice.received.isEmpty())
        assertEquals(emptyList<SpokenLine>(), call.speaker.spoken)
    }

    companion object {
        const val JUDGE_MS = 2_500L
    }
}
