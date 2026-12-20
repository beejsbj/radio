package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-312. Speech time and processing time can straddle a stop or a claim deadline. */
class SpeechTimeAdmissionTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val first = "Otto, read the meeting list"
    private val old = "cancel the blue parcel"
    private val fresh = "Otto, check the green parcel"
    private val room = "the counter is closed"
    private val strict = CallSettings(handsFree = true, cues = true,
        admission = Admission.Isolated, withoutJudge = WithoutJudge.NameOnly)

    private fun timeline(settings: CallSettings = strict) = CallTimeline(CallEngine("speech-time")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = true
        burooj.checksVoice = true
        backend.tools["blue parcel"] = "cancel"
        backend.tools["green parcel"] = "lookup"
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto),
            ownVoice = true, startedLocked = true) }
        ticks(untilMs = 25_000)
    }

    // The first turn goes at 3 s. Its answer starts at 5.6 s, after the aside ends
    // at 5 s but before the one-second pause admits it to the judge queue at 6 s.
    // "Stop" starts at 5.85 s. The interruption verdict arrives at 7.05 s.
    private fun overReply(delay: Long, positive: Boolean = false, end: Boolean = false,
                          lateName: Boolean = false, afterStop: Boolean = false): CallTimeline {
        val call = timeline(strict.copy(endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_000,
            withoutJudge = if (positive) WithoutJudge.Open else WithoutJudge.NameOnly))
        if (positive) call.judge = FallbackJudge(Judge { q ->
            when (q) {
                is JudgeQuestion.Interruption -> JudgeAnswer.Interruption.Stop
                is JudgeQuestion.Addressed -> JudgeAnswer.Addressed(otto.id)
                else -> error("Unexpected question")
            }
        })
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == old) delay else 100 }
        call.backend.answers("otto", "The first meeting is at noon and the second one is at four.", afterMs = 2_280)
        call.burooj.says(first, 1_000, 2_000)
        call.burooj.says(old, 4_000, 5_000)
        call.burooj.says("stop", 5_850, 6_400)
        if (end) call.at(7_500) { CallEvent.EndRequested(it) }
        if (lateName) call.burooj.says("Otto", 10_200, 10_700)
        if (afterStop) call.burooj.says(fresh, 7_600, 8_200)
        if (!end) call.burooj.says("Radio, that felt off", 14_000, 15_000)
        call.run(untilMs = 22_000)
        assertEquals(listOf(7_050L), call.speaker.stoppedAt)
        assertEquals(6_000L, call.actions.single {
            ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == old
        }.at)
        return call
    }

    private fun assertRetired(call: CallTimeline) {
        val marks = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }
        val appended = call.actions.mapNotNull { (it.value as? CallAction.AppendTranscript)?.line?.text }
        val evidence = "turns=${call.backend.received}, effects=${call.backend.toolCalls}, " +
            "ever appended=${old in appended}, in mark=${marks.any { m -> old in m.toString() }}"
        assertTrue(evidence, call.backend.received.none { old in it.text })
        assertTrue(call.backend.toolCalls.none { it.second == "cancel" })
        assertTrue(appended.none { old in it })
        assertTrue(marks.all { m -> old !in m.toString() })
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.stopped.isEmpty())
        assertEquals(1, call.backend.received.count { it.text == first })
    }

    @Test fun stopRetiresEarlierSpeechAlreadyHeldWhenStopIsAccepted() =
        assertRetired(overReply(100, lateName = true))

    @Test fun stopRetiresEarlierSpeechEvenWhenItIsHeldAfterStopIsAccepted() =
        assertRetired(overReply(3_000, lateName = true))

    @Test fun aPositiveVerdictAfterStopCannotAdmitTheOlderUnsentRequest() =
        assertRetired(overReply(3_000, positive = true))

    @Test fun endDoesNotReleaseTheEarlierRequestWhileItsVerdictIsPendingAfterStop() =
        assertRetired(overReply(3_000, positive = true, end = true))

    @Test fun aNewRequestSpokenAfterTheStopStillActsOnce() {
        val call = overReply(3_500, afterStop = true)
        assertRetired(call)
        assertEquals(listOf(first, fresh), call.backend.received.map { it.text })
        assertEquals(listOf("lookup" to fresh), call.backend.toolCalls.map { it.second to it.third })
    }

    // End of original speech 2 s, recognition 2.55 s, hold 2.65 s. Deadline
    // 12.65 s with the normal expiry tick at 12.651 s. Each transcript takes 550 ms.
    private fun nameAt(from: Long, to: Long, queued: Boolean = false): CallTimeline {
        val call = timeline()
        call.burooj.says(old, 1_000, 2_000)
        if (queued) {
            // A second utterance has a real negative verdict, never a second hold.
            // It keeps the name in the verdict queue until the first deadline has passed.
            call.judge = FallbackJudge(Judge { q ->
                val words = (q as JudgeQuestion.Addressed).transcript
                when (words) {
                    old -> throw JudgeChainFailed()
                    room -> JudgeAnswer.Addressed(null, toABot = false)
                    else -> JudgeAnswer.Addressed(otto.id)
                }
            })
            call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == room) 3_500 else 100 }
            call.burooj.says(room, 10_400, 11_100)
        }
        call.burooj.says("Otto", from, to)
        call.at(17_000) { CallEvent.Connectivity(it, online = false) }
        call.at(17_500) { CallEvent.Connectivity(it, online = true) }
        call.burooj.says("Radio, that felt off", 19_000, 20_000)
        call.run(untilMs = 23_000)
        assertEquals(2_650L, call.actions.single { it.value == CallAction.PlayCue(Cue.WhoFor) }.at)
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == 12_651L })
        assertTrue(call.events.any { it is CallEvent.SpeechSegment && it.transcript == "Otto" &&
            it.endedAt == to && it.at == to + 550 })
        return call
    }

    private fun assertClaimed(call: CallTimeline) {
        assertEquals("effects=${call.backend.toolCalls}", listOf(old), call.backend.received.map { it.text })
        assertEquals(listOf("cancel" to old), call.backend.toolCalls.map { it.second to it.third })
        assertEquals(listOf(old), call.transcript.map { it.text })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertTrue(old !in mark.toString())
        assertTrue("a claim is not permission to share", call.transcript.single().turnId == null)
    }

    @Test fun oneHeldRequestIsClaimedOnce() = assertClaimed(nameAt(6_000, 6_400))

    @Test fun nameSpokenBeforeDeadlineReachesRecognitionAfterTheExpiryTick() =
        assertClaimed(nameAt(11_800, 12_400))

    @Test fun queuedNameSpokenBeforeDeadlineWaitsForAnEarlierNegativeVerdict() =
        assertClaimed(nameAt(11_800, 12_400, queued = true))

    @Test fun aNameThatEndsAtTheDeadlineIsEligible() =
        assertClaimed(nameAt(12_050, 12_650))

    private fun assertExpired(call: CallTimeline) {
        assertTrue("turns=${call.backend.received}", call.backend.received.none { old in it.text })
        assertTrue(call.backend.toolCalls.isEmpty())
        assertTrue(call.actions.none { (it.value as? CallAction.AppendTranscript)?.line?.text == old })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertTrue(old !in mark.toString())
    }

    @Test fun aNameThatEndsJustPastTheDeadlineCannotReleaseOldSpeech() =
        assertExpired(nameAt(12_100, 12_651))

    @Test fun aNameEntirelyAfterTheDeadlineCannotReleaseOldSpeech() =
        assertExpired(nameAt(13_000, 13_400))
}
