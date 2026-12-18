package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A missing result must neither authorise a replacement nor silence Otto for the call. */
class CorrectionRecoveryTest {
    private enum class Gap { Restart, NoStart, Unknown, NoAnswer, NoCompletion }

    @Test fun backendRestart() = recover(Gap.Restart)
    @Test fun missingStart() = recover(Gap.NoStart)
    @Test fun unknownStop() = recover(Gap.Unknown)
    @Test fun unansweredStop() = recover(Gap.NoAnswer)
    @Test fun signalWithoutCompletion() = recover(Gap.NoCompletion)

    @Test fun anUnheardWarningCannotReleaseTheHold() = recover(Gap.Unknown, cut = true)
    @Test fun aLateStartStillStopsOnlyTheOldJob() = recover(Gap.NoStart, late = true)

    private fun recover(gap: Gap, cut: Boolean = false, late: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val first = "Otto, email Sam the report"
        val change = "Otto, actually, email Alex instead"
        val fresh = "Otto, what time is it"
        val call = CallTimeline(CallEngine("recover")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            speaker.msPerChar = 25
            if (cut) speaker.fails(ScriptedSpeaker.Failure.CutOff) { "start fresh" in it }
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
            ticks(untilMs = 75_000)
            // The email goes through. Its completion (and in one case its start) never arrives in this call.
            backend.works("otto", "email Sam", finishesAnyway = true, streamLagMs = 500_000,
                startAfterMs = if (gap == Gap.NoStart) 500_000 else 80)
            backend.stopUnavailable = gap == Gap.Unknown
            backend.stopAnswerLost = gap == Gap.NoAnswer
            backend.works("otto", "clock", reply = "Three o'clock.", effectAfterMs = 500)
            burooj.says(first, 1_000, 1_800)
            burooj.says(change, 4_000, 4_800)
            if (gap == Gap.Restart) at(10_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            // A new address alone cannot end the wait before the warning.
            if (gap != Gap.Restart) burooj.says("Otto, what day is it", 24_000, 24_800)
            at(44_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send to Sam", turnId = "t_1")) }
            burooj.says("yes", 46_000, 46_600)
            burooj.says("try again", 49_500, 50_200)
            burooj.says("the other one", 53_000, 53_700)
            burooj.says("Otto, try again", 56_500, 57_200)
            if (late) at(67_300) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "recover-turn-1")) }
            burooj.says(first, 59_000, 59_800)
            // On the cut path, overlap the first warning instead of waiting for it to be heard.
            if (cut) burooj.says("Otto, I checked, start fresh", 35_700, 36_500)
            else burooj.says("Otto, I checked, start fresh", 62_000, 62_800)
            burooj.says(fresh, 67_000, 67_800)
        }.run(untilMs = 75_000)

        if (cut) {
            assertEquals(listOf(first), call.backend.received.map { it.text })
            assertEquals(mapOf("email Sam" to 1), call.backend.effects)
            assertTrue(call.backend.cardAnswers.isEmpty())
            assertTrue(call.speaker.spoken.count { "start fresh" in it.text } >= 2)
            return
        }
        val stop = if (late) listOf(TurnStopOutcome.AlreadyFinished) else when (gap) {
            Gap.NoStart, Gap.NoAnswer -> emptyList()
            Gap.Unknown -> listOf(TurnStopOutcome.Unknown)
            else -> listOf(TurnStopOutcome.Stopping)
        }
        assertEquals(stop, call.events.filterIsInstance<CallEvent.TurnStopped>().map { it.outcome })
        assertEquals(if (gap == Gap.NoStart && !late) emptyList() else listOf("recover-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(listOf(first, fresh), call.backend.received.map { it.text })
        assertEquals(listOf(first, fresh), call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(mapOf("email Sam" to 1, "clock" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertTrue(call.speaker.spoken.none { "send to Sam" in it.text })
        assertEquals(1, call.speaker.spoken.count { it.text == "Three o'clock." })
        // The named retry after the warning gets feedback, without sending the request.
        assertTrue(call.speaker.spoken.any { it.at in 57_200L..59_000L && it.text == "Still waiting. I didn't send that." })
        // The recovery warning played out before the next speech, even though no result arrived.
        val warning = call.actions.mapNotNull { it.value as? CallAction.Speak }
            .single { "I can't confirm that stop" in it.text && "start fresh" in it.text }
        assertTrue(call.events.filterIsInstance<CallEvent.Playback>().any {
            it.utteranceId == warning.utteranceId && it.at in 35_000L..44_000L && it.state == PlaybackState.Finished
        })
    }
}
