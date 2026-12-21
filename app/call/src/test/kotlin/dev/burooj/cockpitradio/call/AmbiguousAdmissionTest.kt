package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbiguousAdmissionTest {
    private val otto = CallBot("otto", "Otto")
    private val email = "Otto, email Sam the report"
    private val clarify = "I didn't stop or send anything. Say which request you want to change."

    private fun call(delayed: String?) = CallTimeline(CallEngine("unclear")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == delayed) 3_700L else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
            listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
        ticks(untilMs = 40_000)
        burooj.says(email, 1_000, 1_800)
    }

    @Test fun aNegatedStopCannotAnswerAnApproval() = card("Otto, don't stop the email", approval = true)
    @Test fun aQuestionCannotBecomeDictation() = card("Otto, I mean what time is it?", approval = false)
    @Test fun mentioningTheReportCannotAnswerItsApproval() = card("Otto, actually when is the report due?", approval = true)

    private fun card(words: String, approval: Boolean) {
        val call = call(words).apply {
            if (approval) backend.works("otto", "email", asks = "email Sam")
            else {
                backend.works("otto", "email", effectAfterMs = 50_000)
                at(3_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "recipient", "Which recipient?", turnId = "t_1")) }
            }
            burooj.says(words, 9_000, 9_800)
            burooj.says(if (approval) "yes" else "Sam", 27_000, 27_800)
        }.run(untilMs = 26_999)
        val prompt = if (approval) "email Sam" else "Which recipient?"
        assertTrue(call.speaker.spoken.any { it.at < 9_000 && prompt in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.effects.isEmpty())
        call.checkClarification(14_050, email) // 9.8 s speech end + recognition + addressing.
        call.run(untilMs = 40_000)
        val answer = if (approval) CallAction.AnswerApproval("otto", "a_t_1", true)
            else CallAction.AnswerQuestion("otto", "recipient", "Sam")
        assertEquals(listOf(answer), call.backend.cardAnswers)
        assertEquals(if (approval) mapOf("email" to 1) else emptyMap(), call.backend.effects)
        assertEquals(listOf(email), call.backend.received.map { it.text })
        assertTrue(call.backend.stopped.isEmpty())
    }

    @Test fun delayedVerdictCannotSelectTheOnlyJobLeft() = twoJobs(claim = false)
    @Test fun claimingAfterOneJobEndsCannotSelectTheOther() = twoJobs(claim = true)

    private fun twoJobs(claim: Boolean) {
        val timer = "Otto, set a timer"
        val cancel = if (claim) "scratch that" else "Otto, scratch that"
        val call = call(cancel.takeUnless { claim }).apply {
            backend.works("otto", "email", effectAfterMs = 6_500)
            backend.works("otto", "timer", effectAfterMs = 24_000)
            burooj.says(timer, 3_500, 4_300)
            burooj.says(cancel, 7_000, 7_800)
            if (claim) burooj.says("Otto", 14_000, 14_800)
        }.run(untilMs = 40_000)
        val admitted = if (claim) 15_350L else 12_050L
        assertTrue(call.events.any { it is CallEvent.Run && it.at in 8_450L until admitted &&
            it.event == RunEvent.TurnCompleted("otto", "t_1", null, "success") })
        if (claim) assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) })
        call.checkClarification(admitted, email, timer)
        assertEquals(mapOf("email" to 1, "timer" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    private fun CallTimeline.checkClarification(after: Long, vararg turns: String) {
        assertTrue(backend.stopped.isEmpty())
        assertEquals(turns.toList(), backend.received.map { it.text })
        assertEquals(turns.toList(), actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        val speech = actions.mapNotNull { it.value as? CallAction.Speak }.single { it.text == clarify }
        val audio = events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == speech.utteranceId }
        assertEquals(listOf(PlaybackState.Started, PlaybackState.Finished), audio.map { it.state })
        assertTrue(audio.first().at >= after)
    }
}
