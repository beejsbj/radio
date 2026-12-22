package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.FeedbackCodec
import dev.burooj.cockpitradio.call.*
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A mark may leave the phone before the app decides whom the caller was addressing. */
class LiveFeedbackPrivacyTest {
    @Test fun markerInTheSameStretchExcludesThePendingAside() = runTest { checkMark(sameStretch = true) }
    @Test fun markerWhileAddressingIsPendingExcludesTheQueuedAside() = runTest { checkMark(sameStretch = false) }

    private suspend fun checkMark(sameStretch: Boolean) {
        val engine = CallEngine("c_live")
        val judge = FallbackJudge(null)
        val actions = mutableListOf<CallAction>()
        fun event(e: CallEvent) = engine.handle(e).also { actions += it }
        fun stretch(at: Long, text: String) {
            event(CallEvent.SpeechStarted(at))
            event(CallEvent.SpeechSegment(at + 1_250, at, at + 1_000, text, OwnVoice.Burooj))
            event(CallEvent.TurnModelVerdict(at + 1_400, at + 1_000, complete = true))
        }
        suspend fun answer(at: Long, text: String) {
            val ask = actions.filterIsInstance<CallAction.AskJudge>().single {
                (it.question as? JudgeQuestion.Addressed)?.transcript == text
            }
            event(CallEvent.JudgeAnswered(at, ask.questionId, judge.answer(ask.question)))
        }

        val otto = CallBot("otto", "Otto")
        val request = "Otto, check my route options"
        event(CallRuntime.callStarted(0, otto, CallMode.Live, CallSettings(handsFree = true, cues = false),
            ownVoice = true, startedLocked = true))
        stretch(1_000, request)
        answer(2_500, request)
        val job = actions.filterIsInstance<CallAction.StartHandOff>().single()
        event(CallEvent.Run(2_600, RunEvent.TurnStarted("otto", "run", job.clientTurnId)))
        event(CallEvent.LiveVoice(2_700, LiveVoiceEvent.Speaking(true)))
        event(CallEvent.LiveVoice(3_100, LiveVoiceEvent.Said("Checking.")))
        event(CallEvent.LiveVoice(3_200, LiveVoiceEvent.Speaking(false)))

        val aside = "Fixture porch is over there."
        val marker = "Radio, that felt off"
        stretch(5_000, if (sameStretch) "$aside $marker" else aside)
        if (!sameStretch) stretch(7_000, marker)
        // Let the spotter deadline elapse, still before the addressing verdict.
        event(CallEvent.Tick(if (sameStretch) 8_001 else 10_001))
        val mark = actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark
        val feedback = CallFeedback("c_live", VoiceEngine.Default, 0, newRecordId = { "fb_live" })
        val encoded = FeedbackCodec.encode(feedback.marker(mark))
        val fields = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(JsonPrimitive("marker"), fields["kind"])
        assertEquals(JsonPrimitive(otto.id), fields["bot"])
        assertEquals(JsonPrimitive("live"), fields["mode"])
        assertEquals(JsonPrimitive(if (sameStretch) 6_250L else 8_250L), fields["at_ms"])
        assertEquals(JsonPrimitive(true), fields.getValue("settings").jsonObject["hands_free"])

        assertEquals("[]", fields.getValue("transcript").toString())
        answer(10_100, aside)
        assertEquals(listOf(request), actions.filterIsInstance<CallAction.StartHandOff>().map { it.text })
        assertEquals(listOf(request), actions.filterIsInstance<CallAction.SendToLiveVoice>().map { it.text })
        assertFalse(actions.filterIsInstance<CallAction.AppendTranscript>().any { "porch" in it.line.text })
        assertFalse("the feedback body contains the rejected aside", "porch" in encoded)
    }
}
