package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The merge of T-225 (live mode, #36) into T-298 (flowing turns, #34), as timelines (seam 1).
 *
 * T-298 sends a line that names no bot at once and takes it back if the judge says it was meant for the room. That
 * only means something where the line goes to the bot: a run can be stopped, a live voice's words can't. So the
 * send-at-once and the take-back require a Direct start. A fallback keeps the wait (T-350). In a live call every
 * line with the own-voice gate waits for the judge before it reaches the live voice, as T-225 has it, and the bot is
 * sent nothing.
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

    private fun CallTimeline.botSends(): List<Long> = actions.filter { it.value is CallAction.SendVoiceTurn }.map { it.at }
    private fun CallTimeline.takeBacks(): List<CallAction> =
        actions.map { it.value }.filter { it is CallAction.TakeBackTurn || it is CallAction.StopBotTurn }

    @Test
    fun `live - an unnamed line goes to the live voice after the judge, and starts no bot run and no take-back`() {
        val judge = LineJudge()
        val call = call(CallMode.Live, judge)
        call.liveVoice.answers("Ten minutes. Starting now.")
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals("the live voice has it once the judge says it's for a bot",
            listOf(endsAt + JUDGE_MS to "set a timer for ten minutes"), call.liveVoice.received)
        assertEquals(listOf("set a timer for ten minutes"), judge.asked)
        assertTrue("no bot run", call.botSends().isEmpty() && call.backend.received.isEmpty())
        assertTrue("no take-back", call.takeBacks().isEmpty() && call.backend.stopped.isEmpty())
        assertEquals("the line stays in the transcript", 1, call.transcript.count { it.text == "set a timer for ten minutes" })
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
    fun `after a Live refusal, a line for the room never goes to the bot even with Fast saved`() {
        val call = call(CallMode.Live, LineJudge(mapOf(roomLine to toTheRoom)))
        // The provider refuses as the call starts: the call is in direct mode before Burooj speaks.
        call.at(1) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Key)) }
        call.backend.answers("otto", "Sure, opening it.", afterMs = 1_200)
        call.burooj.says(roomLine, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals(CallAction.SwitchMode(CallMode.Direct), call.actions.single { it.value is CallAction.SwitchMode }.value)
        assertEquals(1, call.actions.count { it.value is CallAction.AskJudge })
        assertTrue(call.botSends().isEmpty() && call.backend.received.isEmpty())
        assertTrue(call.takeBacks().isEmpty() && call.backend.stopped.isEmpty())
        assertTrue(call.transcript.none { it.text == roomLine })
        assertTrue(call.liveVoice.received.isEmpty())
        assertEquals(emptyList<SpokenLine>(), call.speaker.spoken)
    }

    companion object {
        const val JUDGE_MS = 2_500L
    }
}
