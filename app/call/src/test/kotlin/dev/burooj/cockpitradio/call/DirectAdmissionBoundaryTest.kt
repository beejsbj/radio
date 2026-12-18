package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Strict Direct, synthetic voice. Verify admission independently of what the speaker plays. */
class DirectAdmissionBoundaryTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val rose = CallBot("rose", "Rose", voice = "synthetic")
    private val settings = CallSettings(handsFree = true, admission = Admission.Isolated,
        withoutJudge = WithoutJudge.NameOnly)
    private fun call() = CallTimeline(CallEngine("direct")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 150
        burooj.handsFree = true
        burooj.checksVoice = true
        backend.tools["parcel"] = "lookup"
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
            roster = listOf(otto, rose), ownVoice = true, startedLocked = true) }
        ticks(untilMs = 35_000)
    }

    private fun CallTimeline.nothingSent() {
        assertEquals(emptyList<String>(), backend.received.map { it.text })
        assertTrue(backend.toolCalls.isEmpty())
        assertTrue(backend.stopped.isEmpty())
        assertTrue(backend.cardAnswers.isEmpty())
        assertTrue(actions.none { it.value is CallAction.AppendTranscript || it.value is CallAction.SwitchBot })
    }

    @Test fun `a named verdict for a bot no longer on the roster cannot fall through to Otto`() {
        val call = call()
        call.judge = Judge { JudgeAnswer.Addressed("rose") }
        call.judgeLatencyMs = 1_000
        call.burooj.says("Rose, look up the parcel", 1_000, 2_000)
        call.at(2_800) { CallEvent.Roster(it, listOf(otto)) }
        call.run(untilMs = 7_000)
        call.nothingSent()
    }

    @Test fun `End while a name waits on two unnamed lines sends nothing`() {
        val call = call()
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == "check the parcel") 3_800L else null }
        call.burooj.says("please keep that", 1_000, 2_000)
        call.burooj.says("check the parcel", 4_000, 5_000)
        call.burooj.says("Rose", 6_000, 6_500)
        call.at(7_500) { CallEvent.EndRequested(it) }
        call.run(untilMs = 10_000)
        call.nothingSent()
    }

    @Test fun `expiry cannot make the remaining fragment safe for a name claim`() {
        val call = call()
        call.burooj.says("don't", 1_000, 2_000)
        call.burooj.says("cancel the parcel", 7_000, 8_000)
        call.burooj.says("Rose", 14_000, 14_500)
        call.run(untilMs = 17_000)
        call.nothingSent()
    }
}
