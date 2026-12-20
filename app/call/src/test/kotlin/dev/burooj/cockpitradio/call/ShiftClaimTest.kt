package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Enrolled, locked-start Direct with cues and judge off. Both scripts really start a delayed lookup. */
class ShiftClaimTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val original = "Otto, look into yesterday's route options"
    private val held = "fixture porch is over there"
    private val other = "fixture parcel is on the left"

    private fun shift(returnAt: Long, interrupted: Boolean, delayed: Boolean = false) = CallTimeline(CallEngine("shift-claim")).apply {
        judge = FallbackJudge(chain = null)
        if (delayed) judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == held) 3_700L else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, cues = false),
            roster = listOf(otto), ownVoice = true, startedLocked = true, protectDirect = true) }
        ticks(untilMs = 48_000)
        backend.answers("otto", "Original route only.", afterMs = 33_000)
        backend.tools["fixture"] = "fixture-effect"
        burooj.says(original, 1_000, 2_000)
        burooj.says(held, 5_000, 5_800)
        if (delayed) {
            burooj.stretch(other, 7_000, 7_800, voice = OwnVoice.Unjudged).forEach { (time, event) -> at(time, event) }
        } else if (interrupted) burooj.someoneElseSays(other, 7_000, 7_800)
        burooj.says("Otto", returnAt, returnAt + 1_000)
        if (interrupted) {
            at(returnAt + 2_000) { CallEvent.Connectivity(it, online = false) }
            at(returnAt + 2_500) { CallEvent.Connectivity(it, online = true) }
            burooj.says("Radio, that felt off", returnAt + 3_500, returnAt + 4_400)
        }
        run(43_000)
    }

    @Test fun anotherSpeakerBreaksTheLinkBetweenAHeldLineAndABareName() {
        for ((time, slow) in listOf(9_000L to false, 23_000L to false, 9_000L to true)) {
            val call = shift(time, interrupted = true, delayed = slow)
            assertEquals(1, call.backend.received.count { it.text == original })
            assertEquals(1, call.transcript.count { it.text == "Original route only." })
            assertTrue("disclosure at $time", call.backend.received.none { "fixture" in it.text })
            assertTrue(call.backend.toolCalls.isEmpty() && call.backend.stopped.isEmpty())
            val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
            assertTrue(listOf(original, held, other).none { it in mark.toString() })
            assertTrue(call.backend.cardAnswers.isEmpty())
            assertTrue(call.transcript.none { "fixture" in it.text })
            assertTrue(call.actions.none { "fixture" in ((it.value as? CallAction.AppendTranscript)?.line?.text ?: "") })
        }
    }

    @Test fun withoutAnotherSpeakerOneHeldLineCanStillBeClaimedOnce() {
        val call = shift(9_000, interrupted = false)
        assertEquals(listOf(original, held), call.backend.received.map { it.text })
        assertEquals(listOf("fixture-effect"), call.backend.toolCalls.map { it.second })
    }
}
