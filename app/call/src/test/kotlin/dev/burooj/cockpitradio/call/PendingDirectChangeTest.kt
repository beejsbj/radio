package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-313, T-457. The caller finishes a change before the first address verdict. */
class PendingDirectChangeTest {
    private val original = "Rose, email Sam the report"
    private val change = "Rose, actually, email Alex the report instead"

    private fun duringSwitch(enrolled: Boolean): CallTimeline {
        val otto = CallBot("otto", "Otto")
        val rose = CallBot("rose", "Rose")
        val call = CallTimeline(CallEngine("switch")).apply {
            judge = FallbackJudge(null)
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == original) 3_000L else 400L }
            burooj.handsFree = true
            burooj.checksVoice = enrolled
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, cues = false),
                listOf(otto, rose), ownVoice = enrolled, startedLocked = false, protectDirect = enrolled) }
            ticks(untilMs = 15_000)
            backend.works("rose", "email")
            burooj.says(original, 1_000, 1_800)
            burooj.says(change, 2_800, 3_600)
        }.run(untilMs = 15_000)
        assertEquals(listOf(original, change), call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        return call
    }

    @Test fun aChangeInTheSameVerdictCannotLetTheOriginalLeaveThePhone() {
        val call = duringSwitch(enrolled = false)
        assertEquals(1, call.actions.count { it.value is CallAction.AskJudge })
        assertTrue(call.backend.received.toString(), call.backend.received.isEmpty())
        assertTrue(call.backend.stopped.isEmpty() && call.backend.effects.isEmpty())
        assertTrue(call.speaker.spoken.single().text.startsWith("I didn't send the original request."))
    }

    @Test fun aSeparateVerdictStillStopsTheAlreadyAdmittedOriginal() {
        val call = duringSwitch(enrolled = true)
        assertEquals(2, call.actions.count { it.value is CallAction.AskJudge })
        assertEquals(listOf(original), call.backend.received.map { it.text })
        assertEquals(listOf("switch-turn-1"), call.backend.stopped.map { it.second })
        assertTrue(call.backend.effects.isEmpty())
    }
}
