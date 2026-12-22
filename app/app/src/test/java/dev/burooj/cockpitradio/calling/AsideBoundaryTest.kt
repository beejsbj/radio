package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.call.Admission
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.JudgeQuestion
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.WithoutJudge
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-312 at the app–plugin boundary: an aside said on a call never reaches the plugin as a turn, a stored message, a
 * replayed event or a feedback excerpt. The real engine plays a hands-free call with an enrolled voice and the judge's
 * chain off (the default); what crosses to the plugin goes to [FakeBackend], the plugin's stand-in, as [CallRuntime]
 * sends it: turns by `sendVoiceTurn`, judge questions through [callJudge], marks through [CallFeedback]. Synthetic
 * speech only. The engine's own timelines are `AsideTimelineTest` in `:call`.
 */
class AsideBoundaryTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val aside = "delete the old drafts"

    private class Played(guard: Boolean, private val unanswered: String? = null, private val playOut: Boolean = false) {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        private val judge = callJudge(fake)
        private val feedback = CallFeedback("c_test", VoiceEngine.Default, 0, newRecordId = { "fb_test" })
        private val engine = CallEngine("c_test")
        private val events = mutableListOf<CallEvent>()
        val actions = mutableListOf<CallAction>()
        val sentAt = mutableListOf<Long>()
        // [guard]: the strict setting Burooj opts into with the judge off (WithoutJudge.NameOnly; T-312); off, today's
        // behaviour (WithoutJudge.Open) on T-298's path.
        val settings = CallSettings(handsFree = true, gateQuietMs = 60_000,
            admission = if (guard) Admission.Isolated else Admission.Fast,
            withoutJudge = if (guard) WithoutJudge.NameOnly else WithoutJudge.Open)

        /** Burooj says [text] from [from] to [to]: the pause is confirmed 300 ms on, the transcript 250 ms after that. */
        fun says(text: String, from: Long, to: Long) {
            events += CallEvent.SpeechStarted(from)
            events += CallEvent.TurnModelVerdict(to + 400, pausedAt = to, complete = true)
            events += CallEvent.SpeechSegment(to + 550, from, to, text, OwnVoice.Burooj)
        }

        fun at(event: CallEvent) {
            events += event
        }

        suspend fun play(bot: CallBot, untilMs: Long) {
            events += CallEvent.CallStarted(0, bot, CallMode.Direct, settings, ownVoice = true)
            for (t in 1_000L..untilMs step 1_000L) events += CallEvent.Tick(t)
            for (event in events.sortedBy { it.at }) handle(event)
        }

        private suspend fun handle(event: CallEvent) {
            for (action in engine.handle(event).also { actions += it }) when (action) {
                is CallAction.SendVoiceTurn -> {
                    sentAt += event.at
                    fake.sendVoiceTurn(action.bot.id, action.text, action.clientTurnId)
                    val id = "t_${fake.voiceTurns.size}"
                    fake.turnStarted(action.bot.id, id, action.clientTurnId)
                    handle(CallEvent.Run(event.at, RunEvent.TurnStarted(action.bot.id, id, action.clientTurnId)))
                }
                is CallAction.StopBotTurn -> {
                    val outcome = CallRuntime.stopRun(fake, action).first
                    handle(CallEvent.TurnStopped(event.at, action.bot.id, action.turnId, outcome))
                }
                // The chain is off: the phone's rules answer at once.
                is CallAction.AskJudge -> {
                    if (unanswered != null && (action.question as? JudgeQuestion.Addressed)?.transcript == unanswered) continue
                    handle(CallEvent.JudgeAnswered(event.at, action.questionId, judge.answer(action.question)))
                }
                is CallAction.Speak -> if (playOut) {
                    handle(CallEvent.Playback(event.at, action.utteranceId, PlaybackState.Started))
                    handle(CallEvent.Playback(event.at, action.utteranceId, PlaybackState.Finished))
                }
                is CallAction.MarkFeltOff -> fake.sendFeedback(feedback.marker(action.mark))
                else -> Unit
            }
        }
    }

    /** Every place the plugin could keep or act on [text]: what a bot received, its stored log, feedback. */
    private suspend fun Played.reached(text: String): List<String> =
        fake.delivered.map { it.text }.filter { text in it } +
            fake.voiceTurns.map { it.second }.filter { text in it } +
            fake.history("otto", null, 100).messages.map { it.text }.filter { text in it } +
            fake.feedback.map { it.toString() }.filter { text in it }

    private fun aCall(guard: Boolean) = Played(guard, playOut = true).apply {
        says("Otto, set a timer for ten minutes", 1_000, 2_500)
        says(aside, 8_000, 9_000)
        says("Radio, that felt off", 12_000, 13_200)
        says("Otto, make it fifteen", 16_000, 17_000)
        // The network drops and comes back after the held line's time has run out.
        at(CallEvent.Connectivity(18_000, online = false))
        at(CallEvent.Connectivity(40_000, online = true))
        // “Stopping” only acknowledged the request. The cancellation arrives on the resumed stream.
        if (guard) {
            at(CallEvent.Run(40_100, RunEvent.TurnCompleted("otto", "t_1", null, "cancelled")))
            says("Otto, set a fifteen minute timer", 50_000, 51_000)
        }
    }

    @Test fun `an aside reaches the plugin in no form, and the requests around it do, in order`() = runTest {
        val call = aCall(guard = true)

        call.play(otto, untilMs = 60_000)

        assertEquals("no turn, stored message or feedback carries it", emptyList<String>(), call.reached(aside))
        assertTrue(call.actions.filterIsInstance<CallAction.Speak>().any { "I didn't send the change" in it.text })
        assertTrue("no automatic replacement on reconnect", call.reached("make it fifteen").isEmpty())
        assertEquals(listOf("Otto, set a timer for ten minutes", "Otto, set a fifteen minute timer"), call.fake.voiceTurns.map { it.second })
        assertEquals(listOf("otto" to "t_1"), call.fake.turnStops)
        assertTrue("only after the fresh request", call.sentAt.last() >= 51_550)
        assertEquals(call.fake.voiceTurns.map { it.second }, call.fake.history("otto", null, 100).messages.map { it.text })
        assertEquals("the mark still reached the intake", 1, call.fake.feedback.size)
    }

    @Test fun `with the guard off, the aside still reaches chat but the mark has no words`() = runTest {
        val call = aCall(guard = false)

        call.play(otto, untilMs = 60_000)

        val reached = call.reached(aside)
        assertTrue("the failure T-312 fixes: $reached", call.fake.voiceTurns.any { it.second == aside })
        assertTrue(call.fake.history("otto", null, 100).messages.any { it.text == aside })
        val mark = call.fake.feedback.single() as FeedbackRecord.Marker
        assertTrue(mark.transcript.isEmpty())
    }

    @Test fun `a stop before the aside times out sends nothing to the plugin even on reconnect`() = runTest {
        val call = Played(guard = true, unanswered = aside)
        call.says("Otto, check the calendar", 1_000, 2_000)
        call.says(aside, 4_000, 5_000)
        call.at(CallEvent.Run(6_000, RunEvent.ApprovalRequested("otto", "a_1", "make a copy")))
        call.says("stop otto", 7_000, 7_500)
        call.at(CallEvent.Connectivity(9_000, online = false))
        call.at(CallEvent.Connectivity(12_000, online = true))
        call.says("Radio, that felt off", 13_000, 14_000)
        call.play(otto, untilMs = 25_000)

        assertTrue(call.actions.any { it is CallAction.StopPlayback })
        assertTrue(call.actions.none { it is CallAction.AnswerApproval })
        assertEquals(listOf("Otto, check the calendar"), call.fake.delivered.map { it.text })
        assertEquals(1, call.fake.feedback.size)
        assertTrue(call.reached(aside).isEmpty())
    }
}
