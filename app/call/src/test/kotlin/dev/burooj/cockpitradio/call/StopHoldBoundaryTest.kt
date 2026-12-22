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

    private fun call(enrolled: Boolean = true, stop: String = "stop", cues: Boolean = false) =
        CallTimeline(CallEngine("hold")).apply {
            judge = FallbackJudge(null)
            burooj.handsFree = true
            burooj.checksVoice = enrolled
            val settings = CallSettings(handsFree = true, cues = cues)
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

    @Test fun aRequestPlacedAfterTheCutSoundsItsRefusalOnceAfterQuiet() = refusedRequest()

    @Test fun aRequestSentBeforeTheCutSoundsItsRefusalOnceAfterQuiet() = refusedRequest(sentBeforeCut = true)

    @Test fun aHeldRefusalStaysSilentWithCuesOffOrAfterEnd() {
        refusedRequest(cues = false)
        refusedRequest(endAt = 16_000L)
    }

    private fun refusedRequest(sentBeforeCut: Boolean = false, cues: Boolean = true, endAt: Long? = null) {
        val ask = "Rose, what about Tuesday"
        val call = call(enrolled = false, cues = cues).apply {
            judgeLatencyFor = { question ->
                if ((question as? JudgeQuestion.Addressed)?.transcript != ask) null
                else if (sentBeforeCut) 1_000L else 3_500L
            }
            burooj.says(ask, 7_000, 8_000)
            if (sentBeforeCut) {
                // Model the transport returning a definitive refusal after the cut, without a run id.
                backend.ignores(rose.id)
                at(13_500) { at ->
                    val request = actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }.single { it.bot == rose }
                    CallEvent.Run(at, RunEvent.TurnCompleted(rose.id, null, request.clientTurnId, "failure"))
                }
            } else {
                backend.refuses(rose.id)
            }
            endAt?.let { at(it) { now -> CallEvent.EndRequested(now) } }
        }.run(untilMs = 26_000)
        val cut = call.speaker.stoppedAt.single()
        val quietUntil = cut + 10_000
        val segment = call.events.filterIsInstance<CallEvent.SpeechSegment>().single { it.transcript == ask }
        assertTrue(segment.endedAt < cut && call.started(forecast) < cut)
        val sent = call.actions.mapNotNull { timed ->
            (timed.value as? CallAction.SendVoiceTurn)?.let { Timed(timed.at, it) }
        }
        assertEquals(listOf(otto to monday, rose to ask), sent.map { it.value.bot to it.value.text })
        val request = sent.last()
        assertEquals(sentBeforeCut, request.at < cut)
        val client = request.value.clientTurnId
        val refusal = call.events.filterIsInstance<CallEvent.Run>().single {
            it.event == RunEvent.TurnCompleted(rose.id, null, client, "failure")
        }
        assertTrue(refusal.at in (cut + 1) until quietUntil)
        assertEquals(client, call.transcript.single { it.text == ask }.directRequestId)
        assertEquals(listOf(CallAction.NoAnswer(rose, client)),
            call.actions.mapNotNull { it.value as? CallAction.NoAnswer })
        assertTrue(call.actions.none { it.value is CallAction.CheckBeforeRepeating })
        assertEquals(listOf(forecast), call.speaker.spoken.map { it.text })

        val requestedCues = call.actions.mapNotNull { it.value as? CallAction.PlayCue }.filter { it.cue == Cue.NoSignal }
        val soundingCues = call.events.filterIsInstance<CallEvent.CueSounding>()
            .filter { it.sounding && it.phrase == Cue.NoSignal.phrase() }
        assertTrue("No signal sounded during the hold", soundingCues.none { it.at in cut until quietUntil })
        endAt?.let {
            assertTrue(it in (refusal.at + 1) until quietUntil)
            assertTrue(call.actions.any { action -> action.at == it && action.value is CallAction.EndCall })
        }
        val shouldSound = cues && endAt == null
        assertEquals("No signal must stay with Rose's request", if (shouldSound) listOf(client) else emptyList<String>(),
            requestedCues.map { it.warningFor })
        assertEquals(if (shouldSound) 1 else 0, soundingCues.size)
        if (shouldSound) assertTrue(soundingCues.single().at in quietUntil..(quietUntil + 1_000))
    }

    private enum class AfterRefusal { Quiet, Complaint, Mute }

    @Test fun ottoRefusalSoundsAfterAnOrdinaryStop() = deferredRefusal(AfterRefusal.Quiet)
    @Test fun aComplaintCancelsOttosDeferredSoundButKeepsTheNotice() = deferredRefusal(AfterRefusal.Complaint)
    @Test fun mutingAndRestoringCuesCannotReviveOttosDeferredSound() = deferredRefusal(AfterRefusal.Mute)

    private fun deferredRefusal(after: AfterRefusal) {
        val call = call(cues = true).apply {
            backend.ignores(otto.id)
            // A short request during Monday's "heard you" would already be silent as a possible echo.
            burooj.says(tuesday, 5_500, 6_100)
            at(13_500) { now ->
                val request = actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }.single { it.text == tuesday }
                CallEvent.Run(now, RunEvent.TurnCompleted(otto.id, null, request.clientTurnId, "failure"))
            }
            when (after) {
                AfterRefusal.Quiet -> Unit
                AfterRefusal.Complaint -> burooj.says("Otto, you keep cutting me off", 15_000, 15_800)
                AfterRefusal.Mute -> {
                    val muted = CallSettings(handsFree = true, cues = false)
                    at(15_000) { CallEvent.SettingsChanged(it, muted) }
                    at(16_000) { CallEvent.SettingsChanged(it, muted.copy(cues = true)) }
                }
            }
            at(29_000) { CallEvent.Tick(it) } // Past both the original and the complaint's quiet.
        }.run(untilMs = 30_000)

        val cut = call.speaker.stoppedAt.single()
        val client = checkNotNull(call.transcript.single { it.text == tuesday }.directRequestId)
        val notice = call.actions.single { it.value is CallAction.NoAnswer }
        assertEquals(CallAction.NoAnswer(otto, client), notice.value)
        assertTrue(notice.at in (cut + 1) until (cut + StopHold.HOLD_MS))
        assertEquals(2, call.actions.count { (it.value as? CallAction.PlayCue)?.cue == Cue.HeardYou })
        assertEquals(listOf(monday, tuesday), call.backend.received.map { it.text })
        assertTrue(call.actions.none { it.value is CallAction.CheckBeforeRepeating })
        if (after == AfterRefusal.Complaint) {
            val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
            assertTrue(mark.interruption && mark.at in (notice.at + 1) until (cut + StopHold.HOLD_MS))
            assertEquals(mark.at, call.actions.single { it.value == CallAction.StopCues }.at)
        }
        val cues = call.actions.mapNotNull { it.value as? CallAction.PlayCue }.filter { it.cue == Cue.NoSignal }
        val sounds = call.events.filterIsInstance<CallEvent.CueSounding>().filter { it.sounding && it.phrase == Cue.NoSignal.phrase() }
        if (after == AfterRefusal.Quiet) {
            assertEquals(client, cues.single().warningFor)
            assertTrue(sounds.single().at in (cut + StopHold.HOLD_MS)..(cut + StopHold.HOLD_MS + 1_000))
        } else assertTrue("stale No signal after $after", cues.isEmpty() && sounds.isEmpty())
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
