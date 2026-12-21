package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The strict free Direct call. Both unnamed lines are the caller's own voice. */
class MixedClaimTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val first = "Otto, check the pickup time"
    private val aside = "please cancel the blue order"
    private val change = "actually check the delivery time instead"
    private val recovery = "Otto, check the delivery time"
    private val settings = CallSettings(handsFree = true, cues = true, admission = Admission.Isolated,
        withoutJudge = WithoutJudge.NameOnly)

    private fun call() = CallTimeline(CallEngine("mixed")).apply {
        judge = FallbackJudge(chain = null)
        judgeLatencyMs = 150
        burooj.handsFree = true
        burooj.checksVoice = true
        backend.tools["blue order"] = "cancel"
        backend.tools["delivery time"] = "lookup"
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
            roster = listOf(otto), ownVoice = true, startedLocked = true) }
        ticks(untilMs = 35_000)
    }

    @Test fun `a bare name cannot send a customer aside and an unnamed change together while Otto works`() {
        for (delay in listOf(150L, 3_700L)) {
            val call = call()
            // In the second case the name arrives before the verdict for the change.
            call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == change) delay else null }
            call.backend.answers("otto", "Noon.", afterMs = 13_000)
            call.backend.answers("otto", "One.")
            call.burooj.says(first, 1_000, 2_000)
            call.burooj.says(aside, 4_000, 5_000)
            call.burooj.says(change, 7_000, 8_000)
            call.burooj.says("Otto", 10_000, 10_500)
            call.at(13_000) { CallEvent.Connectivity(it, online = false) }
            call.at(13_500) { CallEvent.Connectivity(it, online = true) }
            call.burooj.says("Radio, that felt off", 18_000, 19_000)
            call.burooj.says(recovery, 21_000, 22_000)

            call.run(untilMs = 21_001)
            assertTrue("the caller was asked for a name", call.actions.any { (it.value as? CallAction.PlayCue)?.cue == Cue.WhoFor })
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
            assertEquals("ambiguous claim, delay=$delay, effects=${call.backend.toolCalls}",
                listOf(first), call.backend.received.map { it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf("Noon."), call.speaker.spoken.map { it.text })
            val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
            assertEquals(settings, mark.settings)
            assertEquals(listOf(first, "Noon."), call.transcript.map { it.text })
            assertTrue(listOf(first, "Noon.", aside, change).none { it in mark.toString() })

            call.run(untilMs = 35_000)
            assertEquals(listOf(first, recovery), call.backend.received.map { it.text })
            assertEquals(listOf("lookup" to recovery), call.backend.toolCalls.map { it.second to it.third })
            assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.stopped.isEmpty())
            assertEquals(listOf("Noon.", "One."), call.speaker.spoken.map { it.text })
            assertEquals("even a temporary append would expose the aside", listOf(first, "Noon.", recovery, "One."),
                call.actions.mapNotNull { (it.value as? CallAction.AppendTranscript)?.line?.text })
            assertTrue(call.actions.none { it.value is CallAction.TakeBackTurn || it.value is CallAction.StartHandOff })
        }
    }

    @Test fun `a single held line can still be claimed once with a bare name`() {
        val call = call()
        call.backend.answers("otto", "Done.")
        call.burooj.says(aside, 1_000, 2_000)
        call.burooj.says("Otto", 5_000, 5_500)
        call.at(9_000) { CallEvent.Connectivity(it, online = false) }
        call.at(9_500) { CallEvent.Connectivity(it, online = true) }

        call.run(untilMs = 4_000)
        assertTrue(call.backend.received.isEmpty() && call.backend.toolCalls.isEmpty())
        assertTrue(call.actions.any { (it.value as? CallAction.PlayCue)?.cue == Cue.WhoFor })
        call.run(untilMs = 25_000)
        assertEquals(listOf("otto" to aside), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf("cancel" to aside), call.backend.toolCalls.map { it.second to it.third })
        assertEquals(listOf(aside, "Done."), call.transcript.map { it.text })
    }
}
