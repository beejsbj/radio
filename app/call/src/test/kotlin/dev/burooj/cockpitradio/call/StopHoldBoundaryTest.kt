package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-367. Check actual Direct playback across a cut, with no periodic tick. */
class StopHoldBoundaryTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val rose = CallBot("rose", "Rose", voice = "synthetic")
    private val monday = "Otto, what about Monday"
    private val tuesday = "Otto, what about Tuesday"
    private val waiting = "Tuesday is wet."
    private val forecast = "Monday is sunny and warm, Tuesday brings light rain in the afternoon, " +
        "and the rest of the week stays mild and dry."

    private fun call(enrolled: Boolean = true, stop: String = "stop") = CallTimeline(CallEngine("hold")).apply {
        judge = FallbackJudge(null)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, cues = false)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, listOf(otto, rose),
            ownVoice = enrolled, startedLocked = true, protectDirect = enrolled) }
        backend.answers(otto.id, forecast, afterMs = 6_500)
        burooj.says(monday, 1_000, 1_600)
        burooj.says(stop, 10_500, 10_850)
    }

    private fun CallTimeline.started(text: String): Long {
        val id = actions.mapNotNull { it.value as? CallAction.Speak }.single { it.text == text }.utteranceId
        return events.filterIsInstance<CallEvent.Playback>().single {
            it.utteranceId == id && it.state == PlaybackState.Started
        }.at
    }

    // #4 and #9. A different bot needs placement even with no enrolled voice. Move only its verdict.
    @Test fun earlierNamedRequestWaitsOutTheStopEvenWhenPlacedAfterTheCut() {
        val ask = "Rose, what about Tuesday"
        for ((enrolled, delay) in listOf(false to 1_000L, false to 3_500L, true to 3_500L)) {
            val call = call(enrolled).apply {
                judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == ask) delay else null }
                backend.answers(rose.id, waiting)
                burooj.says(ask, 7_000, 8_000)
            }.run(untilMs = 26_000)
            val cut = call.speaker.stoppedAt.single()
            val placed = call.events.filterIsInstance<CallEvent.JudgeAnswered>().single {
                (it.answer as? JudgeAnswer.Addressed)?.botId == rose.id
            }.at
            val asked = call.actions.single {
                ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == ask
            }.at
            val first = call.started(forecast)
            assertTrue(8_000 < asked && asked < first && first < 10_500 && first < placed)
            assertEquals(delay == 3_500L, placed > cut)
            val sent = call.backend.received
            assertEquals(if (enrolled) listOf(monday) else listOf(monday, ask), sent.map { it.text })
            assertTrue(call.backend.stopped.isEmpty())
            if (enrolled) {
                assertTrue(call.actions.none { it.value is CallAction.SwitchBot })
                assertTrue(call.transcript.none { it.text == ask || it.text == waiting })
            } else {
                assertEquals(rose.id, sent.last().botId)
                assertEquals(placed, sent.last().at)
                val began = call.started(waiting)
                assertEquals(cut + 10_000 + call.speaker.firstAudioMs, began)
            }
        }
    }

    @Test fun aRequestAfterTheStopInTheSameStretchCanPlayDuringQuiet() {
        val fresh = "Friday is sunny."
        val call = call(enrolled = false, stop = "stop, what about Friday").apply {
            backend.answers(otto.id, fresh)
        }.run(untilMs = 26_000)
        val cut = call.speaker.stoppedAt.single()
        assertEquals(listOf(monday, "what about Friday"), call.backend.received.map { it.text })
        assertEquals(otto.id, call.backend.received.last().botId)
        assertTrue(call.started(fresh) in (cut + 1) until (cut + 10_000))
    }

    private fun queued() = call().apply {
        backend.answers(otto.id, waiting, afterMs = 4_500)
        burooj.says(tuesday, 3_000, 3_600)
    }

    // #5. Identical words and timing. A room verdict comes later than the speaker check.
    @Test fun aRoomTurnRenewsQuietButAnExcludedVoiceDoesNot() {
        val room = "pass the salt"
        for (owner in listOf(true, false)) {
            val call = queued().apply {
                judge = Judge { q ->
                    when (q) {
                        is JudgeQuestion.Interruption -> InterruptionRules.interruption(q.transcript, q.names, q.verified)
                        is JudgeQuestion.Addressed -> if (q.transcript == room) JudgeAnswer.Addressed(null, false)
                            else AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
                        else -> error("Unexpected question")
                    }
                }
                if (owner) burooj.says(room, 15_000, 16_000) else burooj.someoneElseSays(room, 15_000, 16_000)
            }.run(untilMs = 30_000)
            val cut = call.speaker.stoppedAt.single()
            val segment = call.events.filterIsInstance<CallEvent.SpeechSegment>().single { it.transcript == room }
            assertTrue(segment.at in (cut + 1) until (cut + 10_000))
            assertEquals(if (owner) 1 else 0, call.actions.count {
                ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == room
            })
            assertEquals(owner, call.events.filterIsInstance<CallEvent.JudgeAnswered>()
                .any { it.answer == JudgeAnswer.Addressed(null, false) })
            assertEquals(listOf(monday, tuesday), call.backend.received.map { it.text })
            assertTrue(call.actions.none { (it.value as? CallAction.AppendTranscript)?.line?.text == room })
            val renewed = if (owner) segment.at else cut
            assertEquals(renewed + 10_000 + call.speaker.firstAudioMs, call.started(waiting))
        }
    }

    // #7. A fresh turn may be answered during quiet. Cut that reply as well.
    @Test fun anOlderReplyWaitsForTheMinuteFromTheSecondCut() {
        val fresh = "Wednesday stays dry, with clear skies across the valley for the rest of the day."
        val call = queued().apply {
            backend.answers(otto.id, fresh)
            burooj.says("Otto, what about Wednesday", 13_300, 14_500)
            burooj.says("stop", 18_000, 18_350)
            for (from in 23_000L..71_000L step 8_000L)
                burooj.says("Otto, what's on my list", from, from + 1_200)
        }.run(untilMs = 85_000)
        val cuts = call.speaker.stoppedAt
        assertEquals(2, cuts.size)
        assertEquals(2, call.events.filterIsInstance<CallEvent.Run>().count {
            it.at < cuts.first() && it.event is RunEvent.TurnCompleted
        })
        assertTrue(call.started(fresh) in (cuts.first() + 1) until cuts.last())
        assertTrue(cuts.last() < cuts.first() + 10_000)
        assertEquals(cuts.last() + 60_000 + call.speaker.firstAudioMs, call.started(waiting))
        assertTrue(call.backend.stopped.isEmpty())
    }

    // #11. Check the request beyond withoutStop, as the timer case showed that the two can differ.
    @Test fun differentStopPhrasesKeepTheSecondWordOnAnUnenrolledCall() {
        val call = call(enrolled = false, stop = "wait stop what about Friday").run(untilMs = 26_000)
        assertTrue(call.started(forecast) < call.speaker.stoppedAt.single())
        assertEquals(listOf(monday, "stop what about Friday"), call.backend.received.map { it.text })
        assertTrue(call.backend.stopped.isEmpty())
    }
}
