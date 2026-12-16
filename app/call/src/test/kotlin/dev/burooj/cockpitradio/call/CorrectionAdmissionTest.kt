package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A card already heard before a correction must not accept answers during its addressing decision. */
class CorrectionAdmissionTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val rose = CallBot("rose", "Rose", voice = "synthetic")
    private val original = "Otto, email the report"
    private val correction = "actually, send the email tomorrow instead"

    private fun call(
        reject: Boolean = false, choices: List<String> = listOf("Sam", "Alex"),
        locked: Boolean = false, approval: Boolean = false,
    ) = CallTimeline(CallEngine("admission")).apply {
        judge = FallbackJudge(Judge { question ->
            if (question is JudgeQuestion.Addressed && question.transcript == correction && reject)
                JudgeAnswer.Addressed(null, toABot = false)
            else throw IllegalStateException("no_judge")
        })
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == correction) 3_800L else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
            roster = listOf(otto, rose), ownVoice = true, startedLocked = locked) }
        ticks(untilMs = 40_000)
        backend.works("otto", "original", effectAfterMs = 30_000)
        backend.answers("otto", "Rescheduled.")
        burooj.says(original, 1_000, 1_800)
        at(3_000) {
            CallEvent.Run(it, if (approval) RunEvent.ApprovalRequested(otto.id, "old", "send the email", turnId = "t_1")
                else RunEvent.QuestionAsked(otto.id, "old", "Which recipient?", choices, turnId = "t_1"))
        }
        burooj.says(correction, 9_000, 9_800)
    }

    @Test fun `choice and free text during admission reach neither the card nor the bot`() {
        for (choices in listOf(listOf("Sam", "Alex"), emptyList())) {
            val call = call(choices = choices)
            call.burooj.says("Sam", 11_000, 11_800)
            call.run(untilMs = 30_000)
            assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
            assertEquals(listOf(original, correction), call.backend.received.map { it.text })
            assertTrue(call.transcript.none { it.speaker == Speaker.Burooj && it.text == "Sam" })
            assertEquals(listOf("admission-turn-1"), call.backend.stopped.map { it.second })
            assertTrue(call.backend.effects.isEmpty())
        }
    }

    @Test fun `an old answer started before admission cannot become a turn when its transcript is late`() {
        for (choices in listOf(listOf("Sam", "Alex"), emptyList())) {
            val call = call(choices = choices)
            // The verdict arrives at 14.15 s, between the start and the transcript of this answer.
            call.burooj.says("Sam", 13_500, 14_300)
            call.run(untilMs = 30_000)
            assertTrue(call.backend.cardAnswers.isEmpty())
            assertEquals(listOf(original, correction), call.backend.received.map { it.text })
            assertTrue(call.transcript.none { it.speaker == Speaker.Burooj && it.text == "Sam" })
        }
    }

    @Test fun `a rejected correction needs a fresh reading and a fresh answer`() {
        for (approval in listOf(false, true)) {
            val call = call(reject = true, approval = approval)
            call.burooj.says(if (approval) "yes" else "Sam", 11_000, 11_800)
            call.burooj.says(if (approval) "no" else "Alex", 23_000, 23_800)
            call.run(untilMs = 30_000)
            val readings = call.speaker.spoken.filter { if (approval) "wants to" in it.text else "Which recipient" in it.text }
            assertEquals(2, readings.size)
            assertTrue(readings.last().at >= 14_150)
            val expected = if (approval) CallAction.AnswerApproval("otto", "old", false)
                else CallAction.AnswerQuestion("otto", "old", "Alex")
            assertEquals(listOf(expected), call.backend.cardAnswers)
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original), call.backend.received.map { it.text })
        }
    }

    @Test fun `a closed question cannot revive on rejection`() {
        val call = call(reject = true)
        call.at(12_000) { CallEvent.Run(it, RunEvent.CardClosed("otto", "old")) }
        call.run(untilMs = 30_000)
        assertEquals(1, call.speaker.spoken.count { "Which recipient" in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun `a different bot keeps its answer while Otto waits for a verdict`() {
        val call = CallTimeline(CallEngine("different")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript.endsWith(correction)) 3_800L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto, rose), ownVoice = true, startedLocked = false) }
            ticks(untilMs = 30_000)
            backend.works("otto", "email", effectAfterMs = 25_000)
            backend.works("rose", "timer", asks = "set a timer")
            backend.answers("otto", "Rescheduled.")
            burooj.says(original, 1_000, 1_800)
            burooj.says("Rose, set a timer", 3_000, 3_800)
            burooj.says("Otto, $correction", 9_000, 9_800)
        }
        call.burooj.says("yes", 11_000, 11_800)
        call.run(untilMs = 30_000)
        assertEquals(listOf(CallAction.AnswerApproval("rose", "a_t_2", true)), call.backend.cardAnswers)
        assertEquals(listOf(original, "Rose, set a timer", "Otto, $correction"), call.backend.received.map { it.text })
        assertEquals(mapOf("timer" to 1), call.backend.effects)
    }

    @Test fun `a rejected correction never enables a locked start question`() {
        val call = call(reject = true, locked = true)
        call.at(17_000) { CallEvent.PhoneLocked(it, locked = false) }
        call.burooj.says("Alex", 23_000, 23_800)
        call.run(untilMs = 30_000)
        assertTrue(call.speaker.spoken.any { "Answer it on the phone" in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
    }
}
