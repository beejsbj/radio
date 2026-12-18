package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stopping a spoken answer gives no clue which of two unrelated jobs to cancel. */
class AmbiguousPlaybackStopTest {
    @Test fun noWaitStop() = interrupt("Otto, no wait, stop")
    @Test fun waitNoStopPolitely() = interrupt("Otto, wait no, stop, thank you")
    @Test fun stopAfterTheCut() = interrupt("Otto, no wait", next = "stop")
    @Test fun stopBeforeTheVerdict() = interrupt("Otto, no wait", next = "stop", delay = 3_700)
    @Test fun explicitStopNamesTheOlderJob() = interrupt("Otto, no wait, stop the email", change = true)
    @Test fun emailNamesTheOlderJob() = interrupt("Otto, no wait, email Alex instead", change = true)
    @Test fun splitEmailNamesTheOlderJob() = interrupt("Otto, no wait", next = "email Alex instead", change = true)

    private fun interrupt(first: String, next: String? = null, delay: Long = 100, change: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val email = "Otto, email Sam the report"
        val timer = "Otto, set a timer"
        val question = "Otto, explain the route"
        val route = "Follow the river past the station, cross the bridge and take the path to the park. " +
            "The second entrance leads to the lake and the gardens beyond it."
        val call = CallTimeline(CallEngine("pause")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Interruption) delay else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
            ticks(untilMs = 40_000)
            backend.works("otto", "email", effectAfterMs = 22_000)
            backend.works("otto", "timer", effectAfterMs = 22_000)
            backend.answers("otto", route)
            burooj.says(email, 1_000, 1_800)
            burooj.says(timer, 3_500, 4_300)
            burooj.says(question, 6_000, 6_800)
            burooj.says(first, 10_500, 11_200, if (next == null) TurnModelSays.Complete else TurnModelSays.Incomplete)
            if (next != null) burooj.says(next, 12_100, 12_900)
        }.run(untilMs = 40_000)

        val reply = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { it.text == route }
        val playback = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == reply.utteranceId }
        assertEquals(listOf(PlaybackState.Started, PlaybackState.Stopped), playback.map { it.state })
        assertTrue(playback.first().at < 10_500 && playback.last().at >= 11_200)
        assertEquals(if (change) listOf("pause-turn-1") else emptyList(), call.backend.stopped.map { it.second })
        val expected = listOf(email, timer, question)
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(expected, call.backend.received.map { it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(if (change) mapOf("timer" to 1) else mapOf("email" to 1, "timer" to 1), call.backend.effects)
    }
}
