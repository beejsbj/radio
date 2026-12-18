package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-314. A duck is not permission to join separate thoughts into one claimable request. */
class PlayingMixedClaimTimelineTest {
    @Test fun `the second transcript arrived before the interruption verdict`() = play(3_700)
    @Test fun `the second thought was still being spoken at the interruption verdict`() = play(2_150)
    @Test fun `the same conversation with the interruption settled before the second thought`() = play(100)

    private fun play(interruptionMs: Long) {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val first = "Otto, check the morning pickup"
        val detail = "Otto, explain the route"
        val reply = "Start by the station and head for the park. Follow the river around the bend. " +
            "The last stretch takes you along the waterfront to the hotel."
        val customer = "please cancel the blue order"
        val amendment = "actually check the evening instead"
        val fresh = "Otto, check the evening schedule"
        val call = CallTimeline(CallEngine("playing")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Interruption) interruptionMs else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            val settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
                roster = listOf(otto), ownVoice = true, startedLocked = true) }
            ticks(untilMs = 40_000)
            backend.answers("otto", "Pickup at nine.", afterMs = 21_000)
            backend.answers("otto", reply, afterMs = 1_200)
            backend.answers("otto", "Pickup at six.")
            backend.tools["blue order"] = "cancel"
            backend.tools["evening"] = "lookup"
            burooj.says(first, 1_000, 1_800)
            burooj.says(detail, 3_500, 4_300)
            // Reply starts at 6.47 s. The caller finishes two complete thoughts 2.3 s apart.
            // Both are the enrolled voice. The first transcript arrives at 8.75 s, the second at 11.85 s.
            burooj.says(customer, 7_000, 8_200, TurnModelSays.Complete)
            burooj.says(amendment, 10_500, 11_300, TurnModelSays.Complete)
            burooj.says("Otto", 14_600, 15_250)
            at(17_000) { CallEvent.Connectivity(it, online = false) }
            at(17_500) { CallEvent.Connectivity(it, online = true) }
            burooj.says("Radio, that felt off", 19_000, 20_000)
            burooj.says(fresh, 28_000, 29_000)
        }
        call.run(untilMs = 26_000)
        assertEquals(7_000L to true, call.speaker.volume.first())
        assertEquals(listOf(8_750L + interruptionMs), call.speaker.stoppedAt)
        val addressed = call.actions.mapNotNull { ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript }
        val diagnostic = "delay=$interruptionMs addressing=$addressed effects=${call.backend.toolCalls}"
        assertEquals(diagnostic, listOf(first, detail), call.backend.received.map { it.text })
        assertTrue(diagnostic, call.backend.toolCalls.isEmpty() && call.backend.stopped.isEmpty())
        assertTrue("separate thoughts went through one addressing decision: $addressed",
            addressed.none { customer in it && amendment in it })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertTrue(mark.transcript.any { it.text == first })
        assertTrue(mark.transcript.none { customer in it.text || amendment in it.text })

        call.run(untilMs = 40_000)
        assertEquals(listOf(first, detail, fresh), call.backend.received.map { it.text })
        assertEquals(listOf("lookup" to fresh), call.backend.toolCalls.map { it.second to it.third })
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.stopped.isEmpty())
        assertTrue(call.actions.mapNotNull { (it.value as? CallAction.AppendTranscript)?.line?.text }
            .none { customer in it || amendment in it })
        assertEquals(1, call.speaker.spoken.count { it.text == "Pickup at nine." })
        assertEquals(1, call.speaker.spoken.count { it.text == "Pickup at six." })
    }

    @Test fun namedStopKeepsTheNegationAndTargetsOnlyTheOriginalJob() {
        val otto = CallBot("otto", "Otto")
        val call = CallTimeline(CallEngine("negation")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 3_700L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            val settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, listOf(otto), ownVoice = true) }
            ticks(untilMs = 13_000)
            backend.answers("otto", "Morning booked.", afterMs = 26_000)
            backend.answers("otto", "The early train follows the river. The second train goes by the old station and the park.")
            burooj.says("Otto, book the morning train", 1_000, 1_800)
            burooj.says("Otto, explain the options", 3_500, 4_300)
            burooj.says("Otto, stop, don't", 7_000, 7_500)
            burooj.says("book the morning train, use the evening instead", 8_200, 9_100, TurnModelSays.Incomplete)
            burooj.says("send now", 9_800, 10_300, TurnModelSays.Incomplete)
        }
        call.run(untilMs = 13_000)
        assertEquals(listOf(CallAction.StopBotTurn(otto, "t_1")), call.actions.mapNotNull { it.value as? CallAction.StopBotTurn })
        assertEquals("don't book the morning train, use the evening instead", call.backend.received.last().text)
    }
}
