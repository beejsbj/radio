package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A recognition wait is not permission to claim with different or later speech. */
class SpeechExpiryControlTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val old = "cancel the blue parcel"
    private val fresh = "check the green parcel"
    private val strict = CallSettings(handsFree = true, cues = true,
        admission = Admission.Isolated, withoutJudge = WithoutJudge.NameOnly)

    private fun timeline(settings: CallSettings = strict) = CallTimeline(CallEngine("expiry")).apply {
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

    private fun ignoredBeforeExpiry(voice: OwnVoice?, text: String = "Otto") {
        val call = timeline()
        call.burooj.says(old, 1_000, 2_000)
        // Held at 2650. A stretch begins inside 10 s, but no valid name reaches Radio.
        call.at(11_800) { CallEvent.SpeechStarted(it) }
        if (voice != null) {
            call.at(12_800) { CallEvent.TurnModelVerdict(it, 12_400, complete = true) }
            call.at(12_950) { CallEvent.SpeechSegment(it, 11_800, 12_400, text, voice) }
        }
        call.burooj.says("Otto", 13_200, 13_700)
        call.burooj.says("Otto, $fresh", 16_100, 17_100)
        call.burooj.says("Radio, that felt off", 19_000, 20_000)
        call.run(untilMs = 13_100)
        assertEquals(2_650L, call.actions.single { it.value == CallAction.PlayCue(Cue.WhoFor) }.at)
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == 12_651L })
        assertTrue(call.backend.received.isEmpty())
        assertEquals(listOf(old), call.actions.mapNotNull {
            ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript
        })
        call.run(untilMs = 23_000)
        assertTrue("turns=${call.backend.received}", call.backend.received.none { old in it.text })
        assertEquals(1, call.backend.received.count { it.text == "Otto, $fresh" })
        assertEquals(listOf("lookup"), call.backend.toolCalls.map { it.second })
        assertTrue(call.actions.none { old in ((it.value as? CallAction.AppendTranscript)?.line?.text ?: "") })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertTrue(mark.transcript.none { old in it.text })
    }

    @Test fun missingSegmentCannotExtendTheHoldForAnotherName() = ignoredBeforeExpiry(null)
    @Test fun anEmptyTranscriptCannotExtendTheHoldForAnotherName() = ignoredBeforeExpiry(OwnVoice.Burooj, "")
    @Test fun anotherVoiceCannotExtendTheHoldForAnotherName() = ignoredBeforeExpiry(OwnVoice.SomeoneElse)
    @Test fun anUnverifiedVoiceCannotExtendTheHoldForAnotherName() = ignoredBeforeExpiry(OwnVoice.Unjudged)

    @Test fun aRetiredRequestsTimeoutAndLateVerdictCannotSettleNewerSpeech() {
        val call = timeline(strict.copy(endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_000))
        val first = "Otto, read the meeting list"
        call.judge = FallbackJudge(Judge { q -> when (q) {
            is JudgeQuestion.Interruption -> JudgeAnswer.Interruption.Stop
            is JudgeQuestion.Addressed -> JudgeAnswer.Addressed(otto.id)
            else -> error("Unexpected question")
        } })
        call.judgeLatencyFor = { when ((it as? JudgeQuestion.Addressed)?.transcript) {
            old -> 5_700
            fresh -> 3_000
            else -> 100
        } }
        call.backend.answers("otto", "The first meeting is at noon and the second one is at four.", afterMs = 2_280)
        call.burooj.says(first, 1_000, 2_000)
        call.burooj.says(old, 4_000, 5_000)
        call.burooj.says("stop", 5_850, 6_400)
        call.burooj.says(fresh, 7_600, 8_200)
        call.run(untilMs = 11_800)
        assertEquals(listOf(7_050L), call.speaker.stoppedAt)
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == 10_000L })
        assertTrue(call.events.any { it is CallEvent.JudgeAnswered && it.at == 11_700L })
        assertEquals(listOf(first), call.backend.received.map { it.text })
        val asked = call.actions.single {
            ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == fresh
        }.at
        call.run(untilMs = 20_000)
        assertEquals(listOf(first, fresh), call.backend.received.map { it.text })
        assertEquals(asked + 3_000, call.backend.received.last().at)
        assertEquals(listOf("lookup" to fresh), call.backend.toolCalls.map { it.second to it.third })
    }
}
