package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-367 #1. Characterize the words that reach Direct separately from the playback helper. */
class RepeatedStopTimerTest {
    private val doubled = "stop, stop the timer"
    private val control = "wait, stop the timer"
    private val bare = "stop, stop"

    @Test fun playbackHelperAloneConsumesTheRepeatedVerb() {
        assertEquals("the timer", InterruptionRules.withoutStop(doubled))
        assertEquals("stop the timer", InterruptionRules.withoutStop(control))
        assertEquals("", InterruptionRules.withoutStop(bare))
    }

    @Test fun noOutstandingJobSendsTheWholeRequestOnce() {
        for (words in listOf(doubled, control)) interrupt(words, pending = false, expect = Result.Send)
    }

    @Test fun oneOutstandingTimerStopsOnlyItsRun() {
        for (words in listOf(doubled, control)) interrupt(words, pending = true, expect = Result.StopJob)
    }

    @Test fun bareRepeatedStopCutsOnlyTheReply() {
        for (pending in listOf(false, true)) interrupt(bare, pending, Result.PlaybackOnly)
    }

    @Test fun protectedDirectWaitsForANameBeforeStoppingWork() {
        for (words in listOf(doubled, control)) interrupt(words, pending = true, expect = Result.AskWho, enrolled = true)
    }

    private enum class Result { Send, StopJob, PlaybackOnly, AskWho }

    private fun interrupt(words: String, pending: Boolean, expect: Result, enrolled: Boolean = false) {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val timer = "Otto, set a timer"
        val question = "Otto, explain the route"
        val route = "Follow the river past the station, cross the bridge and take the path to the park. " +
            "The second entrance leads to the lake and the gardens beyond it."
        for (style in listOf(BargeInStyle.DuckThenJudge, BargeInStyle.StopAtOnce)) {
            val case = "$style, $words, pending=$pending, enrolled=$enrolled"
            val call = CallTimeline(CallEngine("timer")).apply {
                judge = FallbackJudge(null)
                judgeLatencyMs = 100
                burooj.handsFree = true
                burooj.checksVoice = enrolled
                val settings = CallSettings(handsFree = true, bargeIn = style, cues = true)
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, listOf(otto),
                    ownVoice = enrolled, startedLocked = true, protectDirect = enrolled) }
                ticks(untilMs = 35_000)
                if (pending) {
                    backend.works(otto.id, "timer", effectAfterMs = 20_000)
                    burooj.says(timer, 1_000, 1_800)
                }
                backend.answers(otto.id, route)
                backend.answers(otto.id, "I heard the request.")
                burooj.says(question, 6_000, 6_800)
                burooj.says(words, 10_500, 11_200)
            }.run(untilMs = 35_000)

            val actions = call.actions.map { it.value }
            val reply = actions.filterIsInstance<CallAction.Speak>().single { it.text == route }
            val playback = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == reply.utteranceId }
            assertEquals(case, listOf(PlaybackState.Started, PlaybackState.Stopped), playback.map { it.state })
            assertTrue(case, playback.first().at < 10_500 && playback.last().at >= 11_200)
            val judged = actions.filterIsInstance<CallAction.AskJudge>().mapNotNull { it.question as? JudgeQuestion.Interruption }
            assertEquals(case, if (style == BargeInStyle.DuckThenJudge) listOf(words) else emptyList(), judged.map { it.transcript })

            val first = listOfNotNull(timer.takeIf { pending }, question)
            val sent = if (expect == Result.Send) first + words else first
            val recorded = if (expect == Result.StopJob) first + words else sent
            val stops = expect == Result.StopJob
            assertEquals(case, sent, actions.filterIsInstance<CallAction.SendVoiceTurn>().map { it.text })
            assertEquals(case, sent, call.backend.received.map { it.text })
            assertEquals(case, recorded, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
            assertEquals(case, if (stops) listOf(CallAction.StopBotTurn(otto, "t_1")) else emptyList(),
                actions.filterIsInstance<CallAction.StopBotTurn>())
            assertEquals(case, if (stops) listOf("timer-turn-1") else emptyList(), call.backend.stopped.map { it.second })
            assertEquals(case, if (pending && !stops) mapOf("timer" to 1) else emptyMap(), call.backend.effects)
            assertEquals(case, if (expect == Result.AskWho) 1 else 0, actions.count { it == CallAction.PlayCue(Cue.WhoFor) })
            assertTrue(case, call.backend.cardAnswers.isEmpty())
        }
    }
}
