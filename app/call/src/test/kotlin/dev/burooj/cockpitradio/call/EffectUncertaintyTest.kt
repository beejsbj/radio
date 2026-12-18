package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-313. The backend records effects even when the call receives no message about them. */
class EffectUncertaintyTest {
    private val otto = CallBot("otto", "Otto")
    private val original = "Otto, email Sam the report"
    private val change = "Otto, actually, email Alex instead"

    private fun CallTimeline.say(text: String, press: Long) {
        burooj.says(text, fromMs = press + 100, toMs = press + 900)
        at(press) { CallEvent.TalkPressed(it) }
        at(press + 1_000) { CallEvent.TalkReleased(it) }
    }

    private fun call() = CallTimeline(CallEngine("effect")).apply {
        judge = FallbackJudge(null)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, roster = listOf(otto), startedLocked = false) }
        ticks(untilMs = 55_000)
        say(original, 1_000)
        say(change, 4_000)
    }

    private fun CallTimeline.checkOnlyOriginal(stop: TurnStopOutcome) {
        // No further speech. A mistaken second send would actually run this second tool.
        backend.works("otto", "replacement", effectAfterMs = 100)
        run(untilMs = 40_000)
        assertEquals(listOf(5_250L to "effect-turn-1"), backend.stopped)
        assertEquals(listOf(stop), events.filterIsInstance<CallEvent.TurnStopped>().map { it.outcome })
        assertEquals("received ${backend.received}", mapOf("original" to 1), backend.effects)
        assertEquals(listOf(original), backend.received.map { it.text })
        assertEquals(listOf(original), actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertTrue(backend.cardAnswers.isEmpty())
    }

    @Test fun successWithoutWords() {
        val call = call()
        // Effect at 5.75 s after the signal. Silent success at 6.77 s.
        call.backend.works("otto", "original", reply = "", effectAfterMs = 3_500, finishesAnyway = true)
        call.checkOnlyOriginal(TurnStopOutcome.Stopping)
    }

    @Test fun alreadyFinishedBeforeWords() {
        val call = call()
        // Effect at 3.25 s. The stop response at 5.35 s beats the reply at 14.25 s.
        call.backend.works("otto", "original", reply = "Sent to Sam.", effectAfterMs = 1_000, streamLagMs = 10_000)
        call.checkOnlyOriginal(TurnStopOutcome.AlreadyFinished)
    }

    @Test fun interruptedAfterEffect() {
        val call = call()
        // A normal interrupt suppresses the future message but cannot undo the effect at 3.25 s.
        call.backend.works("otto", "original", effectAfterMs = 1_000, replyAfterMs = 10_000)
        call.checkOnlyOriginal(TurnStopOutcome.Stopping)
    }

    // Hold the synthetic job's default success beyond the observation window. Inject the actual
    // terminal outcome twice, after the tool commits at 5.75 s, as on a replayed stream.
    private fun afterSignal(outcome: String) {
        val call = call()
        call.backend.works("otto", "original", effectAfterMs = 3_500, replyAfterMs = 120_000, finishesAnyway = true)
        for (time in listOf(6_500L, 7_000L)) {
            call.at(time) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, outcome)) }
        }
        call.checkOnlyOriginal(TurnStopOutcome.Stopping)
    }

    @Test fun failureAfterEffect() = afterSignal("failure")
    @Test fun cancellationAfterEffect() = afterSignal("cancelled")

    @Test fun restartWithNoCompletionNeverSendsTheChange() {
        val call = call()
        call.backend.works("otto", "original", effectAfterMs = 3_500, replyAfterMs = 120_000, finishesAnyway = true)
        call.at(7_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
        call.at(30_000) { CallEvent.EndRequested(it) }
        call.checkOnlyOriginal(TurnStopOutcome.Stopping)
    }

    @Test fun lateApprovalAndReplayCannotActButANewNamedQuestionWorks() {
        val call = call()
        val question = "Otto, what time is it"
        call.backend.works("otto", "original", reply = "", effectAfterMs = 3_500, finishesAnyway = true)
        call.backend.answers("otto", "It is noon.")
        call.at(12_000) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
        call.at(16_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "old", "email Sam", turnId = "t_1")) }
        call.say("yes", 26_000)
        call.run(untilMs = 34_000)
        assertEquals(listOf(5_250L to "effect-turn-1"), call.backend.stopped)
        assertEquals(listOf(original), call.backend.received.map { it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertTrue(call.speaker.spoken.isNotEmpty())
        call.say(question, 36_000)
        call.run(untilMs = 50_000)
        assertEquals(listOf(original, question), call.backend.received.map { it.text })
        assertTrue(call.speaker.spoken.any { it.text == "It is noon." })
        assertEquals(mapOf("original" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun unheardOutcomeRequiresAnotherReportAndANewRequest() {
        for (failure in ScriptedSpeaker.Failure.entries) {
            val call = call()
            call.backend.works("otto", "original", effectAfterMs = 1_000, replyAfterMs = 10_000)
            call.backend.works("otto", "fresh", effectAfterMs = 100)
            call.speaker.fails(failure) { "I didn't send the change" in it }
            call.say("Otto, retry right now", 19_000)
            call.run(untilMs = 35_000)
            assertEquals(listOf(original), call.backend.received.map { it.text })
            assertTrue(call.speaker.spoken.any { it.text.startsWith("The old request may have acted.") })
            assertEquals(mapOf("original" to 1), call.backend.effects)
            val fresh = "Otto, look up my calendar"
            call.say(fresh, 36_000)
            call.run(untilMs = 48_000)
            assertEquals(listOf(original, fresh), call.backend.received.map { it.text })
            assertEquals(mapOf("original" to 1, "fresh" to 1), call.backend.effects)
        }
    }

    @Test fun aBareNameAndUnaddressedWordsCannotResumeWork() {
        val call = call()
        call.backend.works("otto", "original", effectAfterMs = 1_000, replyAfterMs = 10_000)
        call.backend.works("otto", "wrong", effectAfterMs = 100)
        call.say("send to Alex", 22_000)
        call.say("Otto", 26_000)
        call.say("Otto, yes", 30_000)
        call.at(40_000) { CallEvent.EndRequested(it) }
        call.run(untilMs = 48_000)
        assertEquals(listOf(original), call.backend.received.map { it.text })
        assertEquals(mapOf("original" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }
}
