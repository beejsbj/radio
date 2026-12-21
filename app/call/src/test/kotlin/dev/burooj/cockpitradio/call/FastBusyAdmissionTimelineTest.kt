package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A caller may construct raw CallSettings without passing through FeelStore. */
class FastBusyAdmissionTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")

    private fun checkIdleThenBusy(admission: Admission) {
        val first = "list the morning departures"
        val aside = "check the parcel"
        val settings = CallSettings(
            handsFree = true, admission = admission, withoutJudge = WithoutJudge.NameWhileBusy,
        )
        val call = CallTimeline(CallEngine("idle-then-busy")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 150
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) {
                CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto),
                    ownVoice = true, startedLocked = true)
            }
            backend.answers("otto", "Three departures.", afterMs = 10_000)
            burooj.says(first, fromMs = 1_000, toMs = 2_500)
            burooj.says(aside, fromMs = 6_000, toMs = 7_500)
            ticks(untilMs = 18_000)
            run(untilMs = 18_000)
        }

        val canceled = call.actions.filter { it.value is CallAction.TakeBackTurn || it.value is CallAction.StopBotTurn }
        assertTrue("Idle request counted itself as previous work: $canceled", canceled.isEmpty())
        assertEquals(listOf(first), call.backend.received.map { it.text })
        assertTrue(call.transcript.any { it.text == "Three departures." })
        assertTrue(call.transcript.none { it.text == aside })
        assertEquals(1, call.actions.count { (it.value as? CallAction.PlayCue)?.cue == Cue.WhoFor })
    }

    @Test fun fastDoesNotCountTheWatchedLineAsExistingWork() = checkIdleThenBusy(Admission.Fast)
    @Test fun isolatedKeepsTheFirstLineAndHoldsTheSecond() = checkIdleThenBusy(Admission.Isolated)
}
