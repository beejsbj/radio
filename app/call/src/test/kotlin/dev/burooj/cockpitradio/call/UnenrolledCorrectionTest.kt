package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** With no voice enrolled, the stop phrase still names Otto even though Rose has the floor. */
class UnenrolledCorrectionTest {
    @Test fun namedChangeOverRosesApprovalStopsOnlyOtto() = correct()
    @Test fun unfinishedChangeKeepsOttosNameAcrossThePause() = correct(split = true)
    @Test fun rosesCompletedReadingStillAcceptsAFreshAnswer() = correct(readThrough = true)

    private fun correct(split: Boolean = false, readThrough: Boolean = false) {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val rose = CallBot("rose", "Rose", voice = "synthetic")
        val email = "Otto, email Sam the report"
        val timer = "Rose, set a timer"
        val call = CallTimeline(CallEngine("plain")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 100
            if (readThrough) judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 3_000L else null }
            burooj.handsFree = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto, rose), ownVoice = false, startedLocked = false) }
            ticks(untilMs = 80_000)
            backend.works("otto", "Sam", effectAfterMs = 20_000)
            backend.works("rose", "timer", asks = "set the ten minute timer")
            backend.tools["Alex"] = "mail"
            burooj.says(email, 1_000, 1_800)
            burooj.says(timer, 3_500, 4_300)
            if (split) {
                burooj.says("Otto, no wait, email", 6_200, 6_900, TurnModelSays.Incomplete)
                burooj.says("Alex instead", 7_900, 8_700)
            } else burooj.says("Otto, no wait, email Alex instead", 6_200, 6_900)
            // A cut reading stays on the phone. Only answer a whole one, past the stale-answer window.
            if (readThrough) burooj.says("yes", 75_000, 75_800)
        }.run(untilMs = 74_999)

        assertTrue(call.speaker.spoken.any { it.at < 6_200 && "Rose wants to set" in it.text })
        assertEquals(6_200L to true, call.speaker.volume.first())
        assertEquals(if (readThrough) 0 else 1, call.speaker.stoppedAt.size)
        assertEquals(listOf(CallAction.StopBotTurn(otto, "t_1")), call.actions.mapNotNull { it.value as? CallAction.StopBotTurn })
        assertEquals(listOf("plain-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(listOf(email, timer, "email Alex instead"), call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        assertTrue(call.spokenReportForOtto())
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.effects.isEmpty())
        call.run(untilMs = 80_000)
        assertEquals(listOf("otto" to email, "rose" to timer), call.backend.received.map { it.botId to it.text })
        assertTrue(call.backend.toolCalls.isEmpty())
        val expected = if (readThrough) listOf(CallAction.AnswerApproval("rose", "a_t_2", true)) else emptyList()
        assertEquals(expected, call.backend.cardAnswers)
        assertEquals(if (readThrough) mapOf("timer" to 1) else emptyMap(), call.backend.effects)
    }

    private fun CallTimeline.spokenReportForOtto() = speaker.spoken.any {
        it.text.endsWith("I didn't send the change. Check first, then ask Otto again.")
    }
}
