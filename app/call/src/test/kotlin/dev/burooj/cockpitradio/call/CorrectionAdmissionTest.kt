package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A card already heard before a correction must not accept answers during its addressing decision. */
class CorrectionAdmissionTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val rose = CallBot("rose", "Rose", voice = "synthetic")
    private val original = "Otto, email the report"
    private val correction = "actually, send the email tomorrow instead"

    private fun CallTimeline.checkDispatch(vararg sent: String) {
        assertEquals(sent.toList(), actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(sent.toList(), backend.received.map { it.text })
    }

    private fun CallTimeline.localWords() = transcript.filter { it.speaker == Speaker.Burooj }.map { it.text }

    private fun call(
        reject: Boolean = false, choices: List<String> = listOf("Sam", "Alex"),
        locked: Boolean = false, approval: Boolean = false, admission: Admission = Admission.Isolated,
    ) = CallTimeline(CallEngine("admission")).apply {
        judge = FallbackJudge(Judge { question ->
            if (question is JudgeQuestion.Addressed && question.transcript == correction && reject)
                JudgeAnswer.Addressed(null, toABot = false)
            else throw IllegalStateException("no_judge")
        })
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == correction) 3_800L else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, admission = admission),
            roster = listOf(otto, rose), ownVoice = true, startedLocked = locked) }
        ticks(untilMs = 40_000)
        backend.works("otto", "original", effectAfterMs = 30_000)
        backend.answers("otto", "Rescheduled.")
        burooj.says(original, 1_000, 1_800)
        at(3_000) {
            CallEvent.Run(it, if (approval) RunEvent.ApprovalRequested(otto.id, "old", "send the email", turnId = "t_1")
                else RunEvent.QuestionAsked(otto.id, "old", "Which recipient?", choices, turnId = "t_1"))
        }
        burooj.says(correction, 9_000, 9_800)
    }

    @Test fun `choice and free text during admission reach neither the card nor the bot`() {
        for (choices in listOf(listOf("Sam", "Alex"), emptyList())) {
            val call = call(choices = choices)
            call.burooj.says("Sam", 11_000, 11_800)
            call.run(untilMs = 30_000)
            assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
            call.checkDispatch(original)
            assertEquals(listOf(original, correction), call.localWords())
            assertTrue(call.transcript.none { it.speaker == Speaker.Burooj && it.text == "Sam" })
            assertEquals(listOf("admission-turn-1"), call.backend.stopped.map { it.second })
            assertTrue(call.backend.effects.isEmpty())
        }
    }

    @Test fun `an old answer started before admission cannot become a turn when its transcript is late`() {
        for (choices in listOf(listOf("Sam", "Alex"), emptyList())) {
            val call = call(choices = choices)
            // The verdict arrives at 14.15 s, between the start and the transcript of this answer.
            call.burooj.says("Sam", 13_500, 14_300)
            call.run(untilMs = 30_000)
            assertTrue(call.backend.cardAnswers.isEmpty())
            call.checkDispatch(original)
            assertEquals(listOf(original, correction), call.localWords())
            assertTrue(call.transcript.none { it.speaker == Speaker.Burooj && it.text == "Sam" })
        }
    }

    @Test fun `a rejected correction needs a fresh reading and a fresh answer`() {
        for (approval in listOf(false, true)) {
            // Exercise the earlier card policy as a control. Isolated also closes the gate below.
            val call = call(reject = true, approval = approval, admission = Admission.Fast)
            call.burooj.says(if (approval) "yes" else "Sam", 11_000, 11_800)
            call.burooj.says(if (approval) "no" else "Alex", 23_000, 23_800)
            call.run(untilMs = 30_000)
            val readings = call.speaker.spoken.filter { if (approval) "wants to" in it.text else "Which recipient" in it.text }
            assertEquals(2, readings.size)
            assertTrue(readings.last().at >= 14_150)
            val expected = if (approval) CallAction.AnswerApproval("otto", "old", false)
                else CallAction.AnswerQuestion("otto", "old", "Alex")
            assertEquals(listOf(expected), call.backend.cardAnswers)
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original), call.backend.received.map { it.text })
        }
    }

    @Test fun `rereading after rejection cannot itself open an isolated gate`() {
        for (approval in listOf(false, true)) {
            val call = call(reject = true, approval = approval)
            call.burooj.says(if (approval) "yes" else "Sam", 11_000, 11_800)
            call.burooj.says(if (approval) "no" else "Alex", 23_000, 23_800)
            call.run(untilMs = 30_000)
            val readings = call.speaker.spoken.filter { if (approval) "wants to" in it.text else "Which recipient" in it.text }
            assertEquals(2, readings.size)
            assertTrue(readings.last().at >= 14_150)
            assertTrue(call.backend.cardAnswers.isEmpty())
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original), call.backend.received.map { it.text })
        }
    }

    @Test fun `a closed question cannot revive on rejection`() {
        val call = call(reject = true)
        call.at(12_000) { CallEvent.Run(it, RunEvent.CardClosed("otto", "old")) }
        call.run(untilMs = 30_000)
        assertEquals(1, call.speaker.spoken.count { "Which recipient" in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun `a different bot keeps its answer while Otto waits for a verdict`() {
        val call = CallTimeline(CallEngine("different")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript.endsWith(correction)) 3_800L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto, rose), ownVoice = true, startedLocked = false) }
            ticks(untilMs = 30_000)
            backend.works("otto", "email", effectAfterMs = 25_000)
            backend.works("rose", "timer", asks = "set a timer")
            backend.answers("otto", "Rescheduled.")
            burooj.says(original, 1_000, 1_800)
            burooj.says("Rose, set a timer", 3_000, 3_800)
            burooj.says("Otto, $correction", 9_000, 9_800)
        }
        call.burooj.says("yes", 11_000, 11_800)
        call.run(untilMs = 30_000)
        assertEquals(listOf(CallAction.AnswerApproval("rose", "a_t_2", true)), call.backend.cardAnswers)
        call.checkDispatch(original, "Rose, set a timer")
        assertEquals(changed, call.localWords().last())
        assertEquals(listOf("different-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(mapOf("timer" to 1), call.backend.effects)
    }

    @Test fun `a rejected correction never enables a locked start question`() {
        val call = call(reject = true, locked = true)
        call.at(17_000) { CallEvent.PhoneLocked(it, locked = false) }
        call.burooj.says("Alex", 23_000, 23_800)
        call.run(untilMs = 30_000)
        assertTrue(call.speaker.spoken.any { "Answer it on the phone" in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    private val changed = "Otto, $correction"
    private val timer = "Otto, set a timer"
    private val first = "deadline-turn-1"

    /** Sent at 2.35 s, no start by 22.35 s. Correction waits from 21.35 to 25.15 s. */
    private fun deadline(
        start: Long = 24_000, effect: Long = 35_000, reject: Boolean = false,
        changeAt: Long = 20_000, reply: String = "Done.", afterFallback: Boolean = false,
        timerStart: Long = 80, timerEffect: Long = 29_000, locked: Boolean = true, protectDirect: Boolean = false,
    ) = CallTimeline(CallEngine("deadline")).apply {
        judge = FallbackJudge(Judge { q ->
            if (reject && q is JudgeQuestion.Addressed && q.transcript == changed) JudgeAnswer.Addressed(null, toABot = false)
            else throw IllegalStateException("no_judge")
        })
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == changed) 3_800L else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        val mode = if (afterFallback) CallMode.Live else CallMode.Direct
        at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true),
            roster = listOf(otto, rose), ownVoice = true, startedLocked = locked, protectDirect = protectDirect) }
        ticks(untilMs = 225_000)
        val offset = if (afterFallback) 15_000L else 0L
        if (afterFallback) {
            liveVoice.answers("Checking.")
            liveVoice.readResultsVerbatim = true
            backend.answers("otto", "One route.")
            burooj.says("Otto, check my route options", 1_000, 2_000)
            at(10_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        }
        backend.works("otto", "old", reply = reply, effectAfterMs = effect, startAfterMs = start, replyAfterMs = 300)
        backend.works("otto", "timer", effectAfterMs = timerEffect, startAfterMs = timerStart)
        backend.works("otto", "replacement")
        burooj.says(original, offset + 1_000, offset + 1_800)
        burooj.says(timer, offset + 3_500, offset + 4_300)
        burooj.says(changed, offset + changeAt, offset + changeAt + 800)
    }

    @Test fun `start timeout during admission cannot release a second job or lose the target`() {
        // The backend ends the stopped job as interrupted. A later success
        // disputes that outcome before Radio has begun the correction report.
        for (delay in listOf(21_000L, 24_000L)) for (outcome in listOf("interrupted", "success")) {
            val call = deadline(start = delay)
            call.at(26_400) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", first)) }
            call.at(27_000) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", first, outcome)) }
            call.at(27_100) { CallEvent.TurnStopped(it, "otto", "t_1", TurnStopOutcome.Stopping) }
            call.run(untilMs = 45_000)
            val stopAt = maxOf(25_150L, 2_350L + delay)
            assertEquals(listOf(stopAt to first), call.backend.stopped)
            call.checkDispatch(original, timer)
            assertEquals(listOf(original, timer, changed), call.localWords())
            assertEquals(mapOf("timer" to 1), call.backend.effects)
            val expected = if (outcome == "interrupted") Corrections.STOPPED else Corrections.finished(null)
            val reports = call.speaker.spoken.map { it.text }.filter { it.endsWith(Corrections.askAgain(otto)) }
            assertEquals(listOf(expected + " " + Corrections.askAgain(otto)), reports)
            assertTrue(call.actions.none { it.value == CallAction.NoAnswer(otto, first) })
        }
    }

    @Test fun anUnheardWithdrawnApprovalCannotSwallowALaterNamedCorrection() {
        for (withdrawal in listOf(RunEvent.TurnStarted("otto", "other", "b"), RunEvent.CardClosed("otto", "old")))
            checkClosedPrompt(withdrawal, closeAt = 12_100, roomAt = 12_050)
    }

    @Test fun closingAnAudibleApprovalKeepsOnlyTheOverlappingReplyPrivate() {
        val close = RunEvent.CardClosed("otto", "old")
        checkClosedPrompt(close, closeAt = 12_400, roomAt = 12_600)
        checkClosedPrompt(close, closeAt = 12_400, roomAt = 16_500)
    }

    private fun checkClosedPrompt(withdrawal: RunEvent, closeAt: Long, roomAt: Long) {
        for (hold in listOf(false, true)) for (fallback in listOf(false, true))
        for (room in listOf(null, OwnVoice.SomeoneElse, OwnVoice.Unjudged)) {
            val offset = if (fallback) 15_000L else 0L
            val call = deadline(start = 21_000, afterFallback = fallback, locked = false, protectDirect = true)
            call.at(offset + 11_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "other", "a")) }
            call.at(offset + 12_000) {
                CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "old", "send stale email", turnId = "other"))
            }
            call.at(offset + closeAt) { CallEvent.Run(it, withdrawal) }
            val from = offset + roomAt
            if (room != null) call.burooj.stretch("Is the parcel here?", from, from + 800,
                voice = room).forEach { (at, make) -> call.at(at, make) }
            // The voice check arrives 1,350 ms after speech starts.
            if (hold) {
                call.at(from + 1_250) { CallEvent.PhoneHold(it, true) }
                call.at(from + 1_950) { CallEvent.PhoneHold(it, false) }
            }
            call.run(untilMs = offset + 45_000)
            val stale = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { "send stale email" in it.text }
            if (closeAt < 12_300) {
                assertTrue(!stale.beginPlayback())
                assertTrue(call.transcript.none { it.text == stale.text })
            } else {
                val audio = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == stale.utteranceId }
                assertEquals(listOf(PlaybackState.Started, PlaybackState.Finished), audio.map { it.state })
                assertEquals(offset + 12_300, audio.first().at)
                if (roomAt == 12_600L) assertTrue(audio.last().at > from + 800)
                else assertTrue(audio.last().at < from)
            }
            assertTrue(call.backend.cardAnswers.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            if (room != null && roomAt < 16_500) {
                assertTrue(call.backend.stopped.isEmpty())
                assertTrue(call.actions.none { it.value is CallAction.StopBotTurn ||
                    ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == changed })
                assertTrue(call.transcript.none { it.text == changed || it.text == "Is the parcel here?" })
                assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
                continue
            }
            assertEquals(listOf((offset + 25_150) to first), call.backend.stopped)
            assertEquals(listOf(if (fallback) "t_2" else "t_1"),
                call.actions.mapNotNull { (it.value as? CallAction.StopBotTurn)?.turnId })
            assertEquals(mapOf("timer" to 1), call.backend.effects)
        }
    }

    @Test fun aSecondClaimAfterInterruptionCannotKeepTheHeldStopOrApproveTheOldJob() {
        for (fallback in listOf(false, true)) for (cardFirst in listOf(false, true)) for (sameRun in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val originalId = if (fallback) "t_2" else "t_1"
            val id = if (sameRun) originalId else "another"
            val claimant = if (sameRun) "other" else first
            val call = deadline(start = 21_000, afterFallback = fallback, locked = false)
            call.backend.stopAnswerLost = true
            call.at(offset + 25_200) { CallEvent.PhoneHold(it, true) }
            // Original interruption at 25.30 s. The legacy card has no client ID.
            call.at(offset + 25_400) { CallEvent.Run(it, RunEvent.TurnStarted("otto", id, claimant)) }
            call.at(offset + (if (cardFirst) 25_350 else 25_450)) {
                CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send stale email", turnId = id))
            }
            call.at(offset + 26_000) { CallEvent.PhoneHold(it, false) }
            call.burooj.says("yes", offset + 43_000, offset + 43_800)
            call.run(untilMs = offset + 49_000)
            assertEquals(listOf((offset + 25_150) to first), call.backend.stopped)
            assertTrue(call.speaker.spoken.none { "send stale email" in it.text || it.text.startsWith(Corrections.STOPPED) })
            assertEquals(1, call.speaker.spoken.count { it.text == Corrections.UNKNOWN + " " + Corrections.askAgain(otto) })
            assertTrue(call.backend.cardAnswers.isEmpty())
            assertEquals(listOf(original, timer), call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(if (fallback) 1 else 0, call.backend.received.count { it.kind == TurnKind.HandOff })
        }
    }

    @Test fun anInterruptedFinishAfterALostStopTargetCannotConfirmCancellation() {
        for (fallback in listOf(false, true)) for (secondRun in listOf(false, true)) for (late in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val id = if (fallback) "t_2" else "t_1"
            val call = deadline(start = 21_000, afterFallback = fallback)
            call.backend.stopAnswerLost = late
            // The stop goes at 25.15 s. Dispute the ID before the backend's
            // interruption at 25.30 s, then replay that end with no client.
            val rival = if (secondRun) RunEvent.TurnStarted("otto", "another", first)
                else RunEvent.TurnStarted("otto", id, "other")
            call.at(offset + 25_260) { CallEvent.Run(it, rival) }
            if (late) call.at(offset + 29_000) { CallEvent.TurnStopped(it, "otto", id, TurnStopOutcome.AlreadyFinished) }
            call.at(offset + 26_000) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", id, null, "interrupted")) }
            call.run(untilMs = offset + 70_000)
            assertEquals(listOf((offset + 25_150) to first), call.backend.stopped)
            assertEquals(mapOf("timer" to 1), call.backend.effects)
            assertTrue(call.speaker.spoken.none { it.text.startsWith(Corrections.STOPPED) ||
                it.text.startsWith("The original run finished.") })
            assertEquals(1, call.speaker.spoken.count { it.text.startsWith(Corrections.RECOVERY) })
        }
    }

    @Test fun `a real completion during admission reports finished before one replacement`() {
        val call = deadline(start = 21_000, effect = 21_500, reply = "Sent to Sam.")
        val fresh = "Otto, send the new report to Alex"
        call.burooj.says(fresh, 50_000, 50_800)
        call.run(untilMs = 45_000)
        assertTrue(call.backend.stopped.isEmpty())
        assertEquals(1, call.speaker.spoken.count { it.text.startsWith("The original run finished. It reported, Sent to Sam.") })
        assertTrue(call.speaker.spoken.none { it.text == "Sent to Sam." })
        call.checkDispatch(original, timer)
        assertEquals(listOf(original, timer, changed), call.localWords())
        assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
        call.run(untilMs = 65_000)
        call.checkDispatch(original, timer, fresh)
        assertTrue(call.backend.received.last().at > 50_800L)
        assertEquals(mapOf("old" to 1, "timer" to 1, "replacement" to 1), call.backend.effects)
    }

    @Test fun aParkedCorrectionNeedsTheSameRunOwnerThroughAdmission() {
        for (fallback in listOf(false, true)) {
            val run = if (fallback) "t_2" else "t_1"
            val cases = listOf(
                RunEvent.TurnStarted("otto", run, first) to true,
                RunEvent.TurnStarted("otto", run, "other") to false,
                RunEvent.TurnCompleted("otto", run, first, "success", seq = 81) to true,
                RunEvent.TurnCompleted("otto", run, "other", "success", seq = 81) to false,
                RunEvent.TurnCompleted("otto", run, first, "failure", seq = 81) to false,
                RunEvent.TurnCompleted("otto", "unrelated", "other", "success", seq = 81) to true,
                RunEvent.TurnCompleted("rose", run, "other", "success", seq = 81) to true,
            )
            for ((event, canQuote) in cases) {
                val call = deadline(start = 21_000, effect = 21_500, reply = "Sent to Sam.", afterFallback = fallback)
                // The email has finished, but the judge has not admitted the correction yet.
                val replayAt = if (fallback) 39_300L else 24_300L
                call.at(replayAt) { CallEvent.Run(it, event) }
                call.at(replayAt + 50) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", run, first, "success", seq = 82)) }
                val lostOwner = event is RunEvent.TurnStarted && event.clientTurnId == "other" ||
                    event is RunEvent.TurnCompleted && event.turnId == run && event.botId == "otto" && event.clientTurnId == "other"
                if (lostOwner) {
                    call.checkUnresolved(if (fallback) 15_000L else 0L, reject = false)
                    continue
                }
                call.run(untilMs = 60_000)
                assertEquals(if (fallback) 1 else 0, call.backend.received.count { it.kind == TurnKind.HandOff })
                assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
                val report = call.speaker.spoken.single { it.text.startsWith("The original run finished.") }
                assertTrue(report.at > replayAt + 50)
                assertEquals(event.toString(), canQuote, "It reported, Sent to Sam." in report.text)
                assertEquals(!canQuote, "I can't tell which changes took effect." in report.text)
                assertTrue(call.backend.stopped.isEmpty())
                assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            }
        }
    }

    @Test fun endDuringAdmissionCanSaveOnlyAPlayableReply() {
        for (restart in listOf(false, true)) for (outcome in listOf("cancelled", "failure", "success")) {
            val call = deadline(start = 21_000, reject = true)
            val words = "Sent to Sam."
            call.at(24_100) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "draft", words, true)) }
            call.at(24_150) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", first, outcome)) }
            if (restart) call.at(24_200) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            call.at(24_500) { CallEvent.EndRequested(it) }
            call.run(untilMs = 26_000)
            assertTrue(call.speaker.spoken.none { it.text == words })
            assertEquals(if (outcome == "success") 1 else 0, call.transcript.count { it.text == words })
        }
    }

    @Test fun contradictoryEndsDuringAdmissionCannotConfirmAStopOrAResult() {
        for (fallback in listOf(false, true)) {
            val run = if (fallback) "t_2" else "t_1"
            val at = if (fallback) 39_100L else 24_100L
            val stop = RunEvent.TurnCompleted("otto", run, first, "cancelled", seq = 80)
            val success = stop.copy(outcome = "success", seq = 81)
            fun replay(initial: RunEvent.TurnCompleted, next: RunEvent.TurnCompleted, reject: Boolean = false): CallTimeline {
                val call = deadline(start = 21_000, afterFallback = fallback, reject = reject)
                call.at(at) { CallEvent.Run(it, RunEvent.BotMessage("otto", run, "draft", "Sent to Sam.", true)) }
                call.at(at + 50) { CallEvent.Run(it, initial) }
                call.at(at + 200) { CallEvent.Run(it, next) }
                call.at(at + 250) { CallEvent.Run(it, initial) }
                call.run(untilMs = at + 7_000)
                assertTrue(call.backend.stopped.isEmpty())
                assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
                return call
            }
            for ((initial, next) in listOf(stop to success, success to stop, stop.copy(outcome = "failure") to success)) {
                val call = replay(initial, next)
                val report = call.speaker.spoken.single { it.at > at }.text
                assertEquals(Corrections.finished(null) + " " + Corrections.askAgain(otto), report)
            }
            // Two clients claim one run, or two runs claim one client. At
            // the stop deadline only the uncertainty warning is justified.
            for (rival in listOf(stop.copy(clientTurnId = "other", seq = 81), success.copy(turnId = "another"))) {
                val disputed = replay(stop, rival)
                assertEquals(listOf(Corrections.UNKNOWN), disputed.speaker.spoken.filter { it.at > at }.map { it.text })
                disputed.checkUnresolved(if (fallback) 15_000L else 0L, reject = false)
            }
            for (other in listOf(stop.copy(seq = 81), success.copy(turnId = "another", clientTurnId = "other"),
                success.copy(botId = "rose"))) {
                val report = replay(stop, other).speaker.spoken.single { it.at > at }.text
                assertTrue(report.startsWith(Corrections.STOPPED))
            }
            val confirmed = replay(success, success.copy(seq = 82), reject = true)
            assertEquals(listOf("Sent to Sam."), confirmed.speaker.spoken.filter { it.at > at }.map { it.text })
            for (silent in listOf(replay(stop, success, reject = true), replay(success, stop, reject = true))) {
                assertTrue(silent.speaker.spoken.none { it.at > at })
                assertEquals(1, silent.actions.count { it.value == CallAction.NoAnswer(otto, first) })
            }
        }
    }

    @Test fun aFinishDuringAdmissionCannotChooseBetweenDrafts() = disputedReply(24_100)

    @Test fun conflictingWordsAfterParkingCannotBecomeTheCorrectionReport() {
        disputedReply(24_300)
        disputedReply(24_300, earlyFinish = true)
        disputedReply(24_300, messageId = "m_t_1")
    }

    private fun disputedReply(atMs: Long, earlyFinish: Boolean = false, messageId: String = "other") {
        val call = deadline(start = 21_000, effect = 21_500, reply = "I didn't send it.")
        // The usual message arrives at 24.15 s, completion at 24.17 s and admission
        // at 25.15 s. Also exercise a run parked before either message arrived.
        if (earlyFinish) call.at(24_100) {
            CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", first, "success"))
        }
        call.at(atMs) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", messageId, "Sent to Sam.", true)) }
        call.run(untilMs = 45_000)
        call.checkDispatch(original, timer)
        assertTrue(call.backend.stopped.isEmpty())
        val words = call.speaker.spoken.map { it.text }
        assertEquals(1, words.count { it.startsWith("The original run finished. I can't tell which changes took effect.") })
        assertTrue(words.none { "Sent to Sam." in it || "I didn't send it." in it })
        assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
    }

    @Test fun `completion without a spoken reply is still proof the admitted target finished`() {
        val call = deadline(start = 21_000, effect = 21_500, reply = "")
        call.run(untilMs = 45_000)
        assertTrue(call.backend.stopped.isEmpty())
        assertTrue(call.speaker.spoken.any { it.text.startsWith("The original run finished. I can't tell which changes took effect.") })
        call.checkDispatch(original, timer)
        assertEquals(listOf(original, timer, changed), call.localWords())
        assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
    }

    @Test fun aRejectedCorrectionReleasesTheOriginalReplyOnceOwnershipIsClear() {
        val rivalEnd = RunEvent.TurnCompleted("otto", "disputed", first, "failure")
        for (clearAt in listOf(24_900L, 25_400L)) {
            rejectedReply(23_800, rivalEnd, clearAt, effect = 21_500)
        }
    }

    @Test fun anUnboundStartCanFinishWithoutAClientIdAfterRejection() {
        // The real start at 23.35 s comes second. Its finish at 26.67 s
        // names only the run, after rejection at 25.15 s.
        val rivalStart = RunEvent.TurnStarted("otto", "disputed", first)
        for (clearAt in listOf(26_000L, 27_000L)) {
            rejectedReply(23_200, rivalStart, clearAt, effect = 24_000)
        }
    }

    @Test fun rejectedCorrectionKeepsTheReplyWhenBothFinishAndStartArriveAfterTheVerdict() {
        // Rejection at 25.15 s, clientless finish at 28.67 s, real start at 30.35 s.
        // Resolve the rival before either event, between them, or after both.
        val rival = RunEvent.TurnStarted("otto", "disputed", first)
        for (clearAt in listOf(27_000L, 29_250L, 31_000L)) {
            rejectedReply(23_200, rival, clearAt, effect = 26_000, start = 28_000)
        }
    }

    private fun rejectedReply(at: Long, rival: RunEvent, clearAt: Long, effect: Long, start: Long = 21_000) {
        for (fallback in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val call = deadline(start = start, effect = effect, reject = true, reply = "Sent to Sam.", afterFallback = fallback)
            call.at(offset + at) { CallEvent.Run(it, rival) }
            call.at(offset + clearAt) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", "other")) }
            call.run(untilMs = offset + 215_000)
            val reply = call.speaker.spoken.single { it.text == "Sent to Sam." }
            val finishAt = 2_350L + effect + 320L
            assertTrue(reply.at >= offset + maxOf(clearAt, 25_150L, finishAt, 2_350L + start))
            assertEquals(listOf(original, timer), call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
            assertTrue(call.actions.none { it.value == CallAction.NoAnswer(otto, first) })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
        }
    }

    @Test fun aFirstDraftAfterTheFinishCannotFillASilentReply() {
        for (reject in listOf(false, true)) {
            val call = deadline(start = 21_000, effect = 21_500, reject = reject, reply = "Late draft.")
            // This finish precedes even the first message at 24.15 s.
            call.at(24_100) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", first, "success")) }
            call.run(untilMs = 45_000)
            assertTrue(call.speaker.spoken.none { "Late draft." in it.text })
            if (reject) assertEquals(1, call.actions.count { it.value == CallAction.NoAnswer(otto, first) })
            else assertEquals(1, call.speaker.spoken.count { it.text.startsWith(Corrections.finished(null)) })
            call.checkDispatch(original, timer)
        }
    }

    @Test fun aReplacementBeforeTheFinishCanStillSupplyTheReply() {
        val call = deadline(start = 21_000, effect = 21_500, reply = "Old draft.")
        call.at(24_160) { CallEvent.Run(it, RunEvent.MessageDeleted("otto", "m_t_1")) }
        call.at(24_165) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "new", "Sent to Sam.", true)) }
        call.run(untilMs = 45_000)
        assertTrue(call.speaker.spoken.none { "Old draft." in it.text })
        assertEquals(1, call.speaker.spoken.count { it.text.startsWith(Corrections.finished("Sent to Sam.")) })
        call.checkDispatch(original, timer)
    }

    @Test fun aLateDraftCannotReplaceTheReplyWhileOwnershipIsUnclear() {
        // The real start at 23.35 or 24.85 s can trail its own clientless
        // finish. Clear the rival on either side of that delayed start.
        for (fallback in listOf(false, true)) for ((bound, start, clearAt) in listOf(
            Triple(true, 21_000L, 24_900L), Triple(false, 21_000L, 24_900L),
            Triple(false, 22_500L, 24_500L), Triple(false, 22_500L, 24_900L),
        )) {
            val offset = if (fallback) 15_000L else 0L
            val email = if (fallback) "t_2" else "t_1"
            for (reject in listOf(false, true)) for ((draft, deletedAt) in listOf(
                "draft" to null, "m_$email" to null, "older" to 24_160L, "older" to 24_250L,
            )) {
                val call = deadline(start = start, effect = 21_500, reject = reject, reply = "Sent to Sam.", afterFallback = fallback)
                // Exercise both the bound reply and one waiting under only its run ID.
                if (bound) call.at(offset + 23_800) {
                    CallEvent.Run(it, RunEvent.TurnCompleted("otto", "disputed", first, "failure"))
                } else call.at(offset + 23_200) {
                    CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", first))
                }
                // Withdraw the 24.15 s reply just before or just after the finish.
                if (deletedAt != null) call.at(offset + deletedAt) { CallEvent.Run(it, RunEvent.MessageDeleted("otto", "m_$email")) }
                call.at(offset + 24_300) {
                    CallEvent.Run(it, RunEvent.BotMessage("otto", email, draft, "I didn't send it.", true))
                }
                call.at(offset + clearAt) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", "other")) }
                call.run(untilMs = offset + 45_000)
                val words = call.speaker.spoken.map { it.text }
                assertTrue(words.none { "I didn't send it." in it })
                if (reject && deletedAt == null) assertEquals(1, words.count { it == "Sent to Sam." })
                else assertTrue(words.none { "Sent to Sam." in it })
                if (!reject) assertEquals(1, words.count { it.startsWith(Corrections.finished(null)) })
                else if (deletedAt != null) assertEquals(1, call.actions.count { it.value == CallAction.NoAnswer(otto, first) })
                assertTrue(call.backend.stopped.isEmpty())
                assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
                assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            }
        }
    }

    @Test fun anUnrelatedFinishCannotSilenceTwoIdentifiedDirectReplies() {
        for (fallback in listOf(false, true)) for (lateStart in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            // Both requests have left before the unrelated finish.
            // Neither has its own start yet. No correction during this test.
            val call = deadline(start = 4_000, timerStart = 4_000, effect = 10_000,
                reply = "Sent to Sam.", changeAt = 230_000, afterFallback = fallback)
            call.at(offset + 5_500) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "other", null, "success")) }
            if (lateStart) call.at(offset + 9_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "other", null)) }
            call.run(untilMs = offset + 200_000)
            val expected = listOf("Sent to Sam.", "Done.")
            assertEquals(expected, call.speaker.spoken.filter { it.at >= offset }.map { it.text })
            val replies = call.transcript.filter { it.speaker == Speaker.Bot("otto") && it.at >= offset }
            assertEquals(listOf(first, "deadline-turn-2"), replies.map { it.turnId })
            assertEquals(expected, replies.map { it.text })
            assertTrue(call.actions.none { it.value is CallAction.NoAnswer })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
        }
    }

    @Test fun twoLocalClaimsOnAnEarlyTimerReplyCannotAnswerTheEmail() {
        for (fallback in listOf(false, true)) for (timerFirst in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = 18_000, timerStart = 15_000, timerEffect = 10_000,
                reply = "Sent to Sam.", changeAt = 230_000, afterFallback = fallback)
            // Place both claims in the 20 ms between the timer message
            // and its clientless finish. The second send waits for the judge.
            call.run(untilMs = offset + 6_000)
            val timerMessage = call.backend.received.single { it.text == timer }.at + 10_000L + 1_000L
            call.run(untilMs = timerMessage)
            assertTrue(call.events.filterIsInstance<CallEvent.Run>().any {
                it.at == timerMessage && (it.event as? RunEvent.BotMessage)?.turnId == timerId
            })
            val owners = listOf("deadline-turn-2", first)
            for ((i, client) in (if (timerFirst) owners else owners.reversed()).withIndex()) {
                call.at(timerMessage + 10L + i * 5L) {
                    CallEvent.Run(it, RunEvent.TurnCompleted("otto", timerId, client, "success"))
                }
            }
            // Neither request has an independent peer. The later start
            // on the disputed timer cannot make the email attributable.
            call.checkUnresolved(offset, reject = true)
        }
    }

    @Test fun twoLocalFinishesOnTheEmailCannotStopTheTimer() {
        for (late in listOf(false, true)) for (fallback in listOf(false, true)) for (timerFirst in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val emailId = if (fallback) "t_2" else "t_1"
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = 35_000, effect = 21_500, timerStart = 23_000,
                reply = "Sent to Sam.", afterFallback = fallback)
            if (late) call.at(offset + 24_180) {
                CallEvent.Run(it, RunEvent.TurnStarted("otto", emailId, "deadline-turn-2"))
            }
            call.at(offset + if (late) 24_300 else 23_800) { CallEvent.Run(it, RunEvent.TurnStarted("otto", timerId, first)) }
            // Both claims land between the email reply and its clientless end.
            val owners = listOf("deadline-turn-2", first)
            for ((i, client) in (if (timerFirst) owners else owners.reversed()).withIndex()) {
                call.at(offset + 24_160L + i * 5L) {
                    CallEvent.Run(it, RunEvent.TurnCompleted("otto", emailId, client, "success"))
                }
            }
            call.run(untilMs = offset + 65_000)
            assertTrue(call.events.filterIsInstance<CallEvent.Run>().any {
                it.at == offset + 24_150 && (it.event as? RunEvent.BotMessage)?.turnId == emailId
            })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertTrue(call.speaker.spoken.any { it.text.startsWith(Corrections.RECOVERY) })
            assertTrue(call.speaker.spoken.none { it.at >= offset && (it.text.startsWith(Corrections.STOPPED) ||
                it.text.startsWith("The original run finished.") || "Sent to Sam." in it.text || "Done." in it.text) })
        }
    }

    private fun CallTimeline.checkUnresolved(offset: Long, reject: Boolean) {
        // Include the quiet timeout even in the longer fallback timeline.
        at(offset + 222_000) { CallEvent.Tick(it) }
        run(untilMs = offset + 222_000)
        assertTrue(backend.stopped.isEmpty())
        assertEquals(listOf(original, timer), backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
        assertEquals(mapOf("old" to 1, "timer" to 1), backend.effects)
        assertTrue(transcript.none { it.at >= offset && it.speaker == Speaker.Bot("otto") && it.turnId != null })
        assertTrue(speaker.spoken.none { it.at >= offset && ("Done." in it.text || "Sent to Sam." in it.text ||
            "Third reply." in it.text || it.text.startsWith(Corrections.STOPPED) ||
            it.text.startsWith("The original run finished.")) })
        assertEquals(if (reject) 0 else 1, speaker.spoken.count { it.text.startsWith(Corrections.RECOVERY) })
        if (reject) assertEquals(1, actions.count { it.value == CallAction.NoAnswer(otto, first) })
    }

    @Test fun anUnassignedFinishCannotRedirectAnEmailCorrectionToTheTimer() {
        // A timer claims the email at 23.80 s and times out at 25 s on the phone.
        // The email can finish before or after the timeout and admission at
        // 25.15 s. Its own start can even trail the timer's reply.
        for (effect in listOf(21_500L, 22_400L, 23_000L)) for (start in listOf(23_500L, 35_000L))
            checkTimerOverlap(effect, start)
    }

    @Test fun aLateTimerStartReleasesTheEmailWhenTheUnknownFinishWasUnrelated() {
        for (fallback in listOf(false, true)) for (finish in listOf(5_500L, 25_500L)) {
            val offset = if (fallback) 15_000L else 0L
            // The phone gives up on the timer at 25 s. The email finishes at
            // 26.67 s and the timer finally identifies its own run later.
            val call = deadline(start = 4_000, timerStart = 23_000, effect = 24_000,
                reply = "Sent to Sam.", changeAt = 230_000, afterFallback = fallback)
            call.at(offset + finish) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "other", null, "success")) }
            call.run(untilMs = offset + 45_000)
            val reply = call.transcript.single { it.speaker == Speaker.Bot("otto") && it.at >= offset }
            assertEquals(first, reply.turnId)
            assertEquals("Sent to Sam.", reply.text)
            assertTrue(reply.at >= call.timerStartAt())
            assertEquals(1, call.speaker.spoken.count { it.text == reply.text })
            assertEquals(listOf(CallAction.NoAnswer(otto, "deadline-turn-2")), call.actions.mapNotNull { it.value as? CallAction.NoAnswer })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
        }
    }

    @Test fun aTimerReplyBeforeEitherTrueStartCannotAnswerTheEmail() {
        // Timer words arrive before the timer start, then the email start.
        for (effect in listOf(21_500L, 22_400L)) checkTimerOverlap(effect, start = 35_000, timerStart = 32_000)
    }

    @Test fun aClientlessStartCannotIdentifyTheJobToStop() {
        for (fallback in listOf(false, true)) for (unknownAt in listOf(24_000L, 25_100L)) {
            val offset = if (fallback) 15_000L else 0L
            val emailId = if (fallback) "t_2" else "t_1"
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = 23_500, effect = 22_400, reply = "Sent to Sam.",
                afterFallback = fallback, timerStart = 23_000)
            call.at(offset + 23_800) { CallEvent.Run(it, RunEvent.TurnStarted("otto", timerId, first)) }
            // The unidentified start can arrive before or after the 25.07 s finish.
            call.at(offset + unknownAt) { CallEvent.Run(it, RunEvent.TurnStarted("otto", emailId, null)) }
            call.run(untilMs = offset + 65_000)
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            assertTrue(call.speaker.spoken.any { it.text.startsWith(Corrections.RECOVERY) })
            assertTrue(call.speaker.spoken.none { it.text.startsWith(Corrections.STOPPED) })
        }
    }

    private enum class Stray {
        Unidentified, EarlierEmail, DisputedTimer, BothLocal, BothLocalReversed, Closed, ClosedEarly,
        RejectedFinish, TimerFinish, WithReply,
    }

    private fun CallTimeline.strayStart(offset: Long, stray: Stray) {
        val timerClient = "deadline-turn-2"
        val earlier = stray == Stray.EarlierEmail
        val owner = when (stray) {
            Stray.Unidentified -> null
            Stray.EarlierEmail -> first
            Stray.BothLocalReversed -> first
            else -> timerClient
        }
        val rival = when (stray) {
            Stray.Unidentified, Stray.BothLocalReversed -> timerClient
            Stray.EarlierEmail, Stray.DisputedTimer -> "other"
            else -> first
        }
        // The earlier email binding is disputed just after the timer leaves.
        // The other disputes are just before the correction verdict.
        val early = stray in listOf(Stray.ClosedEarly, Stray.RejectedFinish, Stray.TimerFinish)
        val start = offset + if (early) 23_000 else 24_000
        at(if (earlier) offset + 3_000 else start) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "stray", owner)) }
        at(if (earlier) offset + 5_100 else start + 100) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "stray", rival)) }
        if (stray == Stray.WithReply) at(start + 150) {
            CallEvent.Run(it, RunEvent.BotMessage("otto", "stray", "third", "Third reply.", true))
        }
        if (early || stray == Stray.Closed || stray == Stray.WithReply) at(start + 200) {
            val client = when (stray) {
                Stray.RejectedFinish -> first
                Stray.TimerFinish -> timerClient
                else -> null
            }
            CallEvent.Run(it, RunEvent.TurnCompleted("otto", "stray", client, "success"))
        }
    }

    @Test fun aDiscardedStartCannotReleaseTheStopOrAnswerTheEmail() {
        checkTimerOverlap(effect = 23_000, start = 35_000, stray = Stray.Unidentified)
        checkTimerOverlap(effect = 21_500, start = 35_000, stray = Stray.EarlierEmail)
        checkTimerOverlap(effect = 23_000, start = 35_000, stray = Stray.DisputedTimer)
    }

    @Test fun twoLocalClaimsOnASeparateRunCannotIdentifyTheTimer() {
        for (stray in listOf(Stray.BothLocal, Stray.BothLocalReversed, Stray.Closed, Stray.ClosedEarly,
            Stray.RejectedFinish, Stray.TimerFinish, Stray.WithReply)) {
            checkTimerOverlap(effect = 23_000, start = 35_000, stray = stray)
            checkEarlyTimerFinish(stray)
        }
    }

    @Test fun aThirdReplyCannotReleaseTheTimerAfterTheVerdict() {
        for (withdraw in listOf(false, true)) checkEarlyTimerFinish(Stray.WithReply, afterVerdict = true, withdraw = withdraw)
    }

    @Test fun rejectingAnOttoCorrectionWhileTalkingToRoseReleasesOttosTimer() {
        for (fallback in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = 4_000, effect = 90_000, reject = true, afterFallback = fallback,
                timerStart = 90_000, timerEffect = 18_500)
            call.backend.answers("rose", "One route.")
            call.burooj.says("Rose, check the route", offset + 9_000, offset + 9_800)
            // The timer's explicit finish precedes the clientless one.
            // Neither bot has another run event before the assertion.
            call.at(offset + 24_460) {
                CallEvent.Run(it, RunEvent.TurnCompleted("otto", timerId, "deadline-turn-2", "success"))
            }
            call.run(untilMs = offset + 40_000)
            assertEquals(CallAction.SwitchBot(rose), call.actions.mapNotNull { it.value as? CallAction.SwitchBot }.last())
            val reply = call.transcript.single { it.turnId == "deadline-turn-2" && it.speaker == Speaker.Bot("otto") }
            assertTrue(reply.at >= offset + 25_150)
            assertEquals("Done.", reply.text)
            assertEquals(1, call.speaker.spoken.count { it.text == reply.text })
            assertTrue(call.backend.stopped.isEmpty())
        }
    }

    private enum class WaitingReply { Intact, Disputed, Contradictory, Withdrawn }

    @Test fun aReplyQueuedBehindRoseStillNeedsItsOwnerAtPlaybackAndEnd() {
        for (fallback in listOf(false, true)) for (end in listOf(false, true)) for (reply in WaitingReply.values()) {
            val offset = if (fallback) 15_000L else 0L
            val call = deadline(start = 4_000, effect = 90_000, reject = true, afterFallback = fallback,
                timerStart = 90_000, timerEffect = 90_000)
            val route = "Take the longer route along the river."
            val words = "Timer set."
            val id = if (reply == WaitingReply.Disputed) "third" else if (fallback) "t_3" else "t_2"
            call.backend.answers("rose", route, afterMs = 14_000)
            call.burooj.says("Rose, check the route", offset + 9_000, offset + 9_800)
            call.at(offset + 24_440) { CallEvent.Run(it, RunEvent.BotMessage("otto", id, "waiting", words, true)) }
            call.at(offset + 24_460) {
                CallEvent.Run(it, RunEvent.TurnCompleted("otto", id, "deadline-turn-2", "success"))
            }
            // Rejection releases the reply at 25.15 s. Rose still has the speaker.
            when (reply) {
                WaitingReply.Disputed -> call.at(offset + 25_500) {
                    CallEvent.Run(it, RunEvent.TurnStarted("otto", id, "other"))
                }
                WaitingReply.Contradictory -> call.at(offset + 25_500) {
                    CallEvent.Run(it, RunEvent.TurnCompleted("otto", id, "deadline-turn-2", "failure", seq = 82))
                }
                WaitingReply.Withdrawn -> call.at(offset + 25_500) {
                    CallEvent.Run(it, RunEvent.MessageDeleted("otto", "waiting"))
                }
                WaitingReply.Intact -> Unit
            }
            if (end) call.at(offset + 25_800) { CallEvent.EndRequested(it) }
            call.run(untilMs = offset + 40_000)
            val roseAt = call.speaker.spoken.single { it.text == route }.at
            assertTrue(roseAt <= offset + 25_150 && roseAt + route.length * call.speaker.msPerChar > offset + 25_800)
            val intact = reply == WaitingReply.Intact
            val lines = call.transcript.filter { it.text == words }
            assertEquals(if (intact) 1 else 0, lines.size)
            val readings = call.speaker.spoken.filter { it.text == words }
            assertEquals(if (intact && !end) 1 else 0, readings.size)
            if (intact && !end) {
                assertEquals("deadline-turn-2", lines.single().turnId)
                assertTrue(readings.single().at >= roseAt + route.length * call.speaker.msPerChar)
            }
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.filter { it.botId == "otto" && it.kind == TurnKind.Voice }.map { it.text })
        }
    }

    @Test fun aQueuedTimerCanIdentifyTheEmailTooLateToStopIt() {
        for (fallback in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val call = deadline(start = 4_000, timerStart = 23_000, effect = 24_000, reply = "Sent to Sam.",
                afterFallback = fallback)
            call.run(untilMs = offset + 45_000)
            val report = call.speaker.spoken.single { it.text.startsWith("The original run finished.") }
            assertTrue(report.at >= call.timerStartAt())
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
        }
    }

    @Test fun anEarlierUndisputedEmailDoesNotWaitForTheTimer() {
        for (fallback in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val call = deadline(start = 650, timerStart = 90_000, effect = 10_000, reply = "Sent to Sam.",
                changeAt = 230_000, afterFallback = fallback)
            call.run(untilMs = offset + 18_000)
            val line = call.transcript.single { it.speaker == Speaker.Bot("otto") && it.at >= offset }
            assertEquals(first, line.turnId)
            assertEquals("Sent to Sam.", line.text)
            assertEquals(1, call.speaker.spoken.count { it.text == line.text })
            assertTrue(call.backend.stopped.isEmpty())
        }
    }

    // Pair the ambiguous timeline with a control. In the control the
    // wrong claim belongs to a third run, leaving a distinct timer start.
    private fun CallTimeline.competingStart(offset: Long, timerId: String, ambiguous: Boolean) {
        val id = if (ambiguous) timerId else "rival"
        at(offset + 23_800) { CallEvent.Run(it, RunEvent.TurnStarted("otto", id, first)) }
        if (!ambiguous) at(offset + 25_200) { CallEvent.Run(it, RunEvent.TurnStarted("otto", id, "other")) }
    }

    private fun checkTimerOverlap(effect: Long, start: Long, timerStart: Long = 23_000, stray: Stray? = null) {
        for (ambiguous in if (stray == null) listOf(true, false) else listOf(true))
        for (fallback in listOf(false, true)) for (reject in listOf(false, true)) for (withdraw in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val emailId = if (fallback) "t_2" else "t_1"
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = start, effect = effect, reject = reject, reply = "Sent to Sam.",
                afterFallback = fallback, timerStart = timerStart)
            call.competingStart(offset, timerId, ambiguous)
            if (stray != null) call.strayStart(offset, stray)
            if (withdraw) call.at(offset + effect + 2_700) { CallEvent.Run(it, RunEvent.MessageDeleted("otto", "m_$emailId")) }
            if (ambiguous) {
                call.checkUnresolved(offset, reject)
                continue
            }
            call.run(untilMs = offset + 45_000)
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            val replies = call.transcript.filter { it.speaker == Speaker.Bot("otto") && it.turnId == first }
            assertTrue(call.speaker.spoken.none { it.at >= offset && "Done." in it.text })
            val expected = if (reject && !withdraw) listOf("Sent to Sam.") else emptyList()
            assertEquals(expected, replies.map { it.text })
            assertEquals(expected, call.speaker.spoken.map { it.text }.filter { it == "Sent to Sam." })
            assertEquals(if (reject && withdraw) 1 else 0, call.actions.count { it.value == CallAction.NoAnswer(otto, first) })
            if (!reject) assertEquals(1, call.speaker.spoken.count { it.text.startsWith("The original run finished.") })
        }
    }

    @Test fun aTimerFinishDuringAdmissionCannotSettleAnEmailCorrection() {
        for (stray in listOf(null, Stray.Unidentified, Stray.EarlierEmail, Stray.DisputedTimer))
            checkEarlyTimerFinish(stray)
    }

    private fun CallTimeline.timerStartAt() = events.filterIsInstance<CallEvent.Run>().single {
        val start = it.event as? RunEvent.TurnStarted
        start?.clientTurnId == "deadline-turn-2" && start.turnId != "stray"
    }.at

    private fun checkEarlyTimerFinish(stray: Stray?, afterVerdict: Boolean = false, withdraw: Boolean = false) {
        for (ambiguous in if (stray == null) listOf(true, false) else listOf(true))
        for (fallback in listOf(false, true)) for (reject in listOf(false, true)) for (extra in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val timerId = if (fallback) "t_3" else "t_2"
            // The timer replies before its start. Only an undisputed
            // start can distinguish it from the email after admission.
            val call = deadline(start = 23_500, effect = 35_000, reply = "Sent to Sam.", reject = reject,
                afterFallback = fallback, timerStart = 23_000, timerEffect = if (afterVerdict) 19_500 else 18_500)
            if (withdraw) call.at(offset + 25_300) { CallEvent.Run(it, RunEvent.MessageDeleted("otto", "third")) }
            call.competingStart(offset, timerId, ambiguous)
            if (stray != null) call.strayStart(offset, stray)
            if (extra) call.at(offset + 24_000) {
                CallEvent.Run(it, RunEvent.TurnCompleted("otto", "other", null, "success"))
            }
            if (ambiguous) {
                call.checkUnresolved(offset, reject)
                continue
            }
            call.run(untilMs = offset + 50_000)
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertTrue(call.speaker.spoken.none { it.at >= offset && ("Done." in it.text || it.text.startsWith("The original run finished.")) })
            if (reject) {
                assertTrue(call.backend.stopped.isEmpty())
                assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
                assertEquals(listOf("Sent to Sam."), call.transcript.filter { it.turnId == first && it.speaker == Speaker.Bot("otto") }.map { it.text })
            } else {
                assertEquals(listOf(call.timerStartAt() to first), call.backend.stopped)
                assertEquals(mapOf("timer" to 1), call.backend.effects)
                assertEquals(1, call.speaker.spoken.count { it.text.startsWith("One run stopped. Another run may still act.") })
            }
        }
    }

    @Test fun aTimeoutCannotChooseBetweenAnUnassignedFinishAndAnotherJobsStart() {
        val call = deadline(start = 90_000, effect = 21_500, reply = "Sent to Sam.", timerStart = 90_000)
        call.at(23_800) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_2", first)) }
        call.run(untilMs = 65_000)
        call.checkDispatch(original, timer)
        assertTrue(call.backend.stopped.isEmpty())
        assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
        assertTrue(call.speaker.spoken.any { it.text.startsWith(Corrections.RECOVERY) })
        assertTrue(call.speaker.spoken.none { it.text.startsWith(Corrections.STOPPED) || "Sent to Sam." in it.text })
    }

    @Test fun aFinishedEmailCannotRedirectItsStopToTheTimer() {
        val fresh = "Otto, send the new report to Alex"
        // The timer's true start arrives after the email finishes. Cover the finish on
        // either side of admission and a dispute resolved before admission as well.
        for (ambiguous in listOf(true, false))
        for (fallback in listOf(false, true)) for ((effect, timerDelay) in listOf(
            21_500L to 20_000L, 21_500L to 23_000L, 22_630L to 23_000L,
        )) {
            val offset = if (fallback) 15_000L else 0L
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = 21_000, effect = effect, afterFallback = fallback, timerStart = timerDelay,
                reply = if (effect == 22_630L) "I didn't send it." else "Done.")
            // In the last case one draft arrives before admission and the other while unbound.
            if (effect == 22_630L) call.at(offset + 25_000) {
                val email = if (fallback) "t_2" else "t_1"
                CallEvent.Run(it, RunEvent.BotMessage("otto", email, "draft", "Sent to Sam.", true))
            }
            call.competingStart(offset, timerId, ambiguous)
            if (ambiguous) {
                call.checkUnresolved(offset, reject = false)
                continue
            }
            call.burooj.says(fresh, offset + 50_000, offset + 50_800)
            call.run(untilMs = offset + 45_000)
            assertTrue(call.backend.stopped.isEmpty())
            val report = call.speaker.spoken.single { it.text.startsWith("The original run finished.") }
            if (effect == 22_630L) {
                assertTrue(report.text.startsWith(Corrections.finished(null)))
                assertTrue(call.speaker.spoken.none { "Sent to Sam." in it.text || "I didn't send it." in it.text })
            }
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            call.run(untilMs = offset + 65_000)
            assertEquals(fresh, call.backend.received.last().text)
            assertEquals(mapOf("old" to 1, "timer" to 1, "replacement" to 1), call.backend.effects)
        }
    }

    @Test fun aDisputeAfterNoAnswerStillIdentifiesThePreviouslySeenStart() {
        for (fallback in listOf(false, true)) for (finished in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val call = deadline(start = 22_500, effect = if (finished) 35_000 else 210_000, afterFallback = fallback)
            call.at(offset + 24_300) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", first)) }
            call.at(offset + 206_000) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "disputed", "other", "failure")) }
            call.run(untilMs = offset + 220_000)
            assertTrue(call.actions.single { it.value == CallAction.NoAnswer(otto, first) }.at < offset + 206_000)
            if (finished) {
                assertTrue(call.backend.stopped.isEmpty())
                assertTrue(call.speaker.spoken.single { it.text.startsWith("The original run finished.") }.at >= offset + 206_000)
                assertEquals(mapOf("old" to 1, "timer" to 1), call.backend.effects)
            } else {
                assertEquals(listOf(offset + 206_000 to first), call.backend.stopped)
                assertEquals(mapOf("timer" to 1), call.backend.effects)
            }
        }
    }

    @Test fun aDisputeBeforeAdmissionExcludesWaitingAndLateCardsWithoutReplay() {
        for (fallback in listOf(false, true)) for (cardAt in listOf(24_600L, 38_000L)) {
            val offset = if (fallback) 15_000L else 0L
            val timerId = if (fallback) "t_3" else "t_2"
            val call = deadline(start = 22_500, afterFallback = fallback, locked = false, timerEffect = 85_000)
            // The email's own run starts at 24.85 s. Neither claim on the
            // disputed run is repeated after admission at 25.15 s.
            call.at(offset + 24_300) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", first)) }
            call.at(offset + 24_900) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", "other")) }
            call.at(offset + cardAt) {
                CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "old", "send stale email", turnId = "disputed"))
            }
            call.burooj.says("yes", offset + 46_000, offset + 46_800)
            call.at(offset + 51_000) {
                CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "timer", "set a timer", turnId = timerId))
            }
            call.burooj.says("yes", offset + 57_000, offset + 57_800)
            call.run(untilMs = offset + 62_000)
            assertEquals(listOf((offset + 25_150) to first), call.backend.stopped)
            assertTrue(call.speaker.spoken.none { "send stale email" in it.text })
            assertTrue(call.actions.none {
                it.at < offset + 51_000 && (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.YesOrNo
            })
            assertEquals(1, call.speaker.spoken.count { "wants to set a timer" in it.text })
            assertEquals(listOf(CallAction.AnswerApproval("otto", "timer", true)), call.backend.cardAnswers)
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
        }
    }

    @Test fun aRealStartBetweenCompetingClaimsNeedsNoReplayForTheStop() {
        val disputes = listOf(
            RunEvent.TurnStarted("otto", "disputed", "other"),
            RunEvent.TurnCompleted("otto", "disputed", "other", "failure"),
        )
        for (fallback in listOf(false, true)) for (disputeAt in listOf(24_900L, 25_300L)) for (dispute in disputes) {
            val offset = if (fallback) 15_000L else 0L
            val actual = if (fallback) "t_2" else "t_1"
            val call = deadline(start = 22_500, afterFallback = fallback)
            // The real start at 24.85 s falls between the two claims on a different run.
            // Admission at 25.15 s must wait if both starts still look possible.
            call.at(offset + 24_300) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", first)) }
            call.at(offset + disputeAt) { CallEvent.Run(it, dispute) }
            call.at(offset + 25_400) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "disputed", first, "success")) }
            call.run(untilMs = offset + 45_000)
            assertEquals(listOf(offset + maxOf(25_150L, disputeAt) to first), call.backend.stopped)
            assertEquals(listOf(actual), call.actions.mapNotNull { (it.value as? CallAction.StopBotTurn)?.turnId })
            assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
            assertEquals(mapOf("timer" to 1), call.backend.effects)
        }
    }

    @Test fun aDisputedStartCannotStealTheStopFromTheActualRun() {
        // Admission is at 25.15 s. Neither a disputed end before that point nor
        // an actual start on either side of it may cost the original job its stop.
        for (fallback in listOf(false, true)) for (outsideFirst in listOf(false, true)) {
            val offset = if (fallback) 15_000L else 0L
            val actual = if (fallback) "t_2" else "t_1"
            for ((conflict, finish, start) in listOf(
                Triple(24_300L, 24_400L, 24_000L),
                Triple(24_300L, 25_400L, 22_500L),
                Triple(24_300L, 24_400L, 22_500L),
                Triple(24_300L, 25_400L, 24_000L),
                Triple(25_300L, 25_400L, 24_000L),
            )) {
                // A first undisputed start after admission would already have received the stop.
                if (!outsideFirst && conflict > 25_150) continue
                val call = deadline(start = start, afterFallback = fallback)
                val owners = if (outsideFirst) listOf("other", first) else listOf(first, "other")
                for ((i, client) in owners.withIndex()) {
                    call.at(offset + conflict + i) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "disputed", client)) }
                }
                call.at(offset + finish) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "disputed", first, "success")) }
                call.run(untilMs = offset + 45_000)
                val stopAt = offset + maxOf(25_150L, 2_350L + start)
                assertEquals(listOf(stopAt to first), call.backend.stopped)
                assertEquals(listOf(actual), call.actions.mapNotNull { (it.value as? CallAction.StopBotTurn)?.turnId })
                assertEquals(listOf(original, timer), call.backend.received.filter { it.kind == TurnKind.Voice }.map { it.text })
                assertEquals(mapOf("timer" to 1), call.backend.effects)
            }
        }
    }

    @Test fun `wrong starts and a local failure cannot steal the run during admission`() {
        for (id in listOf("t_2", "rival")) {
            val call = deadline()
            call.at(21_600) { CallEvent.Run(it, RunEvent.TurnStarted("rose", "t_1", first)) }
            call.at(21_700) { CallEvent.Run(it, RunEvent.TurnStarted("otto", id, first)) }
            call.at(21_750) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", id, first, "success")) }
            call.at(21_800) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, first, "failure")) }
            if (id == "t_2") {
                // The timer's own ID was disputed. Its earlier start and
                // the competing finish cannot authorize a stop by elimination.
                call.checkUnresolved(0L, reject = false)
            } else {
                call.at(21_850) { CallEvent.Run(it, RunEvent.TurnStarted("otto", id, "other")) }
                call.run(untilMs = 45_000)
                assertEquals(listOf(26_350L to first), call.backend.stopped)
                assertEquals(mapOf("timer" to 1), call.backend.effects)
            }
            call.checkDispatch(original, timer)
            assertEquals(listOf(original, timer, changed), call.localWords())
        }
    }

    @Test fun `a refused original stays refused when the pending correction is rejected`() {
        for (atMs in listOf(21_800L, 23_600L)) {
            val call = deadline(reject = true, start = 60_000, effect = 65_000)
            call.at(atMs) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, first, "failure")) }
            call.run(untilMs = 27_000)
            assertEquals(1, call.actions.count { it.value == CallAction.NoAnswer(otto, first) })
            assertTrue(call.actions.none { it.value == CallAction.CheckBeforeRepeating(first) })
            assertTrue(call.actions.none { (it.value as? CallAction.PlayCue)?.cue == Cue.DeliveryUncertain })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(original, timer), call.backend.received.map { it.text })
        }
    }

    @Test fun `rejection releases the start timeout without stopping the late run`() {
        val call = deadline(reject = true)
        call.run(untilMs = 45_000)
        val missed = call.actions.single { it.value == CallAction.NoAnswer(otto, first) }
        assertTrue(missed.at in 25_150L..26_150L)
        assertTrue(call.backend.stopped.isEmpty())
        assertEquals(listOf(original, timer), call.backend.received.map { it.text })
        assertEquals(mapOf("timer" to 1, "old" to 1), call.backend.effects)
    }

    @Test fun `a restart during admission does not turn a correction into new work`() {
        val call = deadline()
        call.at(21_600) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
        call.run(untilMs = 45_000)
        assertEquals(listOf(26_350L to first), call.backend.stopped)
        call.checkDispatch(original, timer)
        assertEquals(listOf(original, timer, changed), call.localWords())
        assertEquals(mapOf("timer" to 1), call.backend.effects)
    }

    @Test fun `an expired judge uses the named correction once and ignores a late rejection`() {
        val call = deadline(reject = true)
        call.judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == changed) 6_000L else null }
        call.run(untilMs = 45_000)
        assertEquals(listOf(26_350L to first), call.backend.stopped)
        call.checkDispatch(original, timer)
        assertEquals(listOf(original, timer, changed), call.localWords())
        assertEquals(mapOf("timer" to 1), call.backend.effects)
    }

    @Test fun `a rejected correction releases a silent completion once`() {
        val call = deadline(start = 21_000, effect = 21_500, reply = "", reject = true)
        call.run(untilMs = 45_000)
        // The next tick after the rejection is the scheduled judge timeout.
        assertEquals(25_350L, call.actions.single { it.value == CallAction.NoAnswer(otto, first) }.at)
        assertTrue(call.backend.stopped.isEmpty())
        assertEquals(listOf(original, timer), call.backend.received.map { it.text })
    }

    @Test fun `quiet timeout during admission also preserves the original run`() {
        val call = deadline(start = 80, effect = 210_000, changeAt = 180_000)
        call.run(untilMs = 220_000)
        assertEquals(listOf(185_150L to first), call.backend.stopped)
        call.checkDispatch(original, timer)
        assertEquals(listOf(original, timer, changed), call.localWords())
        assertEquals(mapOf("timer" to 1), call.backend.effects)
    }

    private val revised = "Otto, actually, email Lee instead"
    private val clarify = "I didn't stop or send anything. Say which request you want to change."
    private val stale = "I didn't apply that second change to the earlier request. Please say what you want now."

    /** Both changes are spoken before the first verdict at 11.15 s. The next verdict follows the stop. */
    private fun queued(next: String, reject: String? = null, initial: String = changed, fourth: String = "email") =
        CallTimeline(CallEngine("queue")).apply {
            judge = FallbackJudge(Judge { q ->
                if (q is JudgeQuestion.Addressed && q.transcript == reject) JudgeAnswer.Addressed(null, toABot = false)
                else throw IllegalStateException("no_judge")
            })
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript in listOf(initial, next)) 3_800L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto), ownVoice = true, startedLocked = true) }
            ticks(untilMs = 75_000)
            backend.works("otto", "timer", effectAfterMs = 30_000)
            backend.works("otto", "original", effectAfterMs = 35_000)
            backend.works("otto", "email", effectAfterMs = 16_000)
            backend.works("otto", fourth, effectAfterMs = 10_000)
            burooj.says(timer, 1_000, 1_800)
            burooj.says(original, 3_500, 4_300)
            burooj.says(initial, 6_000, 6_800)
            burooj.says(next, 8_000, 8_800)
        }

    private fun checkQueued(next: String, notice: String = stale) {
        val call = queued(next)
        call.run(untilMs = 50_000)
        assertEquals(listOf(7_350L, 11_150L), call.actions.filter {
            val q = (it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed
            q?.transcript in listOf(changed, next)
        }.map { it.at })
        assertEquals(listOf(11_150L to "queue-turn-2"), call.backend.stopped)
        call.checkDispatch(timer, original)
        assertEquals(mapOf("timer" to 1), call.backend.effects)
        assertEquals(listOf(timer, original, changed), call.localWords())
        assertEquals(1, call.speaker.spoken.count { it.text == notice })
        assertTrue(call.speaker.spoken.single { it.text == notice }.at >= 14_950L)
    }

    @Test fun queuedReferenceToAnAlreadyChangedReport() = checkQueued("Otto, actually, shred the report instead")
    @Test fun `queued retry cannot repeat the email after the first stop settles`() = checkQueued(changed)
    @Test fun `queued cancel cannot become a new job after the first stop settles`() = checkQueued("Otto, cancel that", clarify)
    @Test fun `queued revision cannot switch to the replacement after the first stop settles`() = checkQueued(revised)

    @Test fun `a queued change after a cancellation cannot revive the job or stop the timer`() {
        val cancel = "Otto, cancel that"
        val call = queued(revised, initial = cancel)
        call.run(untilMs = 50_000)
        assertEquals(listOf(timer, original), call.backend.received.map { it.text })
        // The ambiguous cancel holds both jobs. Only the subsequent email correction can stop one.
        assertEquals(listOf(14_950L to "queue-turn-2"), call.backend.stopped)
        assertEquals(mapOf("timer" to 1), call.backend.effects)
        assertEquals(1, call.speaker.spoken.count { it.text == clarify })
    }

    @Test fun `rejecting either correction leaves the other eligible without a stale warning`() {
        for (rejected in listOf(changed, revised)) {
            val call = queued(revised, reject = rejected)
            call.run(untilMs = 50_000)
            val accepted = if (rejected == changed) revised else changed
            call.checkDispatch(timer, original)
            assertEquals(listOf(timer, original, accepted), call.localWords())
            assertEquals(listOf("queue-turn-2"), call.backend.stopped.map { it.second })
            assertEquals(mapOf("timer" to 1), call.backend.effects)
            assertTrue(call.speaker.spoken.none { it.text == stale })
        }
    }

    @Test fun `a queued change to another job and a fresh change to the replacement still work`() {
        checkSeparateJobs("Otto, actually, set the timer for fifteen")
    }

    @Test fun `instead shared by two replacements cannot make an email correction stop a timer`() {
        checkSeparateJobs("Otto, actually, set the timer for fifteen instead")
    }

    private fun checkSeparateJobs(other: String) {
        val call = queued(other, fourth = "new timer")
        call.backend.works("otto", "revised")
        val email = "Otto, email Alex tomorrow instead"
        val newTimer = "Otto, set a timer for fifteen"
        val fresh = "Otto, email Lee tomorrow"
        call.burooj.says(email, 35_000, 35_800)
        // Only the email is active. “Instead” cannot start a timer or stop the email.
        call.burooj.says("$newTimer instead", 38_000, 38_800)
        call.burooj.says(newTimer, 45_000, 45_800)
        call.burooj.says(revised, 47_000, 47_800)
        call.burooj.says(fresh, 60_000, 60_800)
        call.run(untilMs = 34_000)
        call.checkDispatch(timer, original)
        assertEquals(listOf(timer, original, changed, other), call.localWords())
        assertEquals(listOf("queue-turn-2", "queue-turn-1"), call.backend.stopped.map { it.second })
        assertTrue(call.backend.effects.isEmpty())
        call.run(untilMs = 44_999)
        call.checkDispatch(timer, original, email)
        assertEquals(1, call.speaker.spoken.count { it.text == clarify && it.at >= 38_000 })
        assertEquals(listOf("queue-turn-2", "queue-turn-1"), call.backend.stopped.map { it.second })
        assertTrue(call.backend.effects.isEmpty())
        call.run(untilMs = 59_000)
        call.checkDispatch(timer, original, email, newTimer)
        assertEquals(revised, call.localWords().last())
        assertEquals(listOf("queue-turn-2", "queue-turn-1", "queue-turn-3"), call.backend.stopped.map { it.second })
        assertEquals(mapOf("new timer" to 1), call.backend.effects)
        call.run(untilMs = 75_000)
        call.checkDispatch(timer, original, email, newTimer, fresh)
        assertEquals(mapOf("new timer" to 1, "revised" to 1), call.backend.effects)
        assertTrue(call.speaker.spoken.none { it.text == stale })
    }

    // By default the original finishes before the name, on either side of the name prompt.
    private fun heldUntilName(
        words: String, reply: String, delay: Long = 100, failure: ScriptedSpeaker.Failure? = null, fallback: Boolean = false,
        effect: Long = 4_500,
    ) = CallTimeline(CallEngine("finished")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == words) delay else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        val mode = if (fallback) CallMode.Live else CallMode.Direct
        at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true, cues = true),
            roster = listOf(otto), ownVoice = true, startedLocked = true, protectDirect = true) }
        if (fallback) at(50) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        ticks(untilMs = 45_000)
        if (failure != null) speaker.fails(failure) { it == reply }
        backend.works("otto", "original", reply = reply, effectAfterMs = effect)
        backend.works("otto", "new", effectAfterMs = 300)
        burooj.says(original, 1_000, 1_800)
        burooj.says(words, 4_000, 4_800)
        burooj.says("Otto", 11_000, 11_500)
    }

    @Test fun stoppingOneRunDoesNotAuthoriseReuseAfterACompetingClaim() {
        val client = "finished-turn-1"
        for (fallback in listOf(false, true)) for (clearAt in listOf(9_900L, 10_100L, 13_000L)) {
            val call = heldUntilName(correction, "Sent.", fallback = fallback, effect = 30_000)
            call.at(10_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "other", client)) }
            call.at(clearAt) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "other", "another")) }
            call.run(untilMs = 18_000)
            assertEquals(listOf(client), call.backend.stopped.map { it.second })
            assertEquals(listOf("t_1"), call.actions.mapNotNull { (it.value as? CallAction.StopBotTurn)?.turnId })
            val report = call.actions.mapNotNull { it.value as? CallAction.Speak }.single {
                it.text == "One run stopped. Another run may still act. " + Corrections.askAgain(otto)
            }
            val heard = call.speaker.spoken.single { it.text == report.text }.at + report.text.length * call.speaker.msPerChar
            call.run(untilMs = heard)
            assertTrue(call.events.filterIsInstance<CallEvent.Playback>().any {
                it.utteranceId == report.utteranceId && it.state == PlaybackState.Finished && it.at == heard
            })
            call.burooj.stretch("Otto, I checked, use my correction", heard + 2_000, heard + 2_800,
                voice = OwnVoice.Burooj).forEach { (at, make) -> call.at(at, make) }
            call.run(untilMs = 45_000)
            assertTrue(call.transcript.none { "use my correction" in it.text || it.text.startsWith(Corrections.STOPPED) })
            call.checkDispatch(original)
            assertTrue(call.backend.effects.isEmpty())
        }
    }

    @Test fun anExpiredOfferIsReplacedBeforeTheFirstAudio() {
        for (fallback in listOf(false, true)) for (restart in listOf(false, true)) {
            val call = heldUntilName(correction, "Sent.", fallback = fallback)
            call.run(untilMs = 11_000)
            call.speaker.firstAudioMs = 2_000
            if (restart) call.at(13_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            else {
                call.at(13_000) { CallEvent.PhoneHold(it, true) }
                call.at(14_000) { CallEvent.PhoneHold(it, false) }
            }
            call.burooj.says("Otto, I checked, use my correction", 25_000, 25_800)
            call.run(untilMs = 45_000)
            val offer = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { "use my correction" in it.text }
            assertTrue(call.events.filterIsInstance<CallEvent.Playback>().none {
                it.utteranceId == offer.utteranceId && it.state == PlaybackState.Started
            })
            val reports = call.transcript.filter { it.speaker == Speaker.Bot("otto") && it.at > 11_500 }
            assertEquals(listOf(Corrections.FINISHED + " " + Corrections.askAgain(otto)), reports.map { it.text })
            call.checkDispatch(original)
            assertEquals(mapOf("original" to 1), call.backend.effects)
        }
    }

    @Test fun aGapOnlyRetiresSavedChangesForRequestsAlreadySentToThatBot() {
        for (fallback in listOf(false, true)) for (bot in listOf("otto", "rose")) {
            // Before send, before finish, before naming, during synthesis, after playback and mid-confirmation.
            for (at in listOf(500L, 3_500L, 10_000L, 12_200L, 23_500L, 24_500L)) {
                val call = heldUntilName(correction, "Sent.", fallback = fallback)
                call.at(at) { CallEvent.Run(it, RunEvent.ReplayGap(bot)) }
                call.burooj.says("Otto, I checked, use my correction", 24_000, 24_800)
                call.run(untilMs = 45_000)
                val reports = call.transcript.filter { it.speaker == Speaker.Bot("otto") && it.at > 11_500 }
                val retired = bot == "otto" && at > 1_000
                val offered = reports.any { "use my correction" in it.text }
                assertEquals(!retired || at >= 23_500, offered)
                if (retired) {
                    if (!offered) assertTrue(reports.any { it.text.endsWith(Corrections.askAgain(otto)) })
                    call.checkDispatch(original)
                    assertEquals(mapOf("original" to 1), call.backend.effects)
                } else {
                    call.checkDispatch(original, correction)
                    assertEquals(mapOf("original" to 1, "new" to 1), call.backend.effects)
                }
            }
        }
    }

    @Test fun aConfirmedChangeCanStillLoseItsEvidenceOnTheSendQueue() {
        val conflict = RunEvent.TurnCompleted("otto", "t_1", "finished-turn-1", "interrupted", seq = 81)
        val updates = listOf(null, RunEvent.ReplayGap("rose"), RunEvent.ReplayGap("otto"),
            RunEvent.BackendRestarted("otto"), conflict, RunEvent.TurnStarted("otto", "rival", "finished-turn-1"))
        for (fallback in listOf(false, true)) for (update in updates) {
            val call = heldUntilName(correction, "Sent.", fallback = fallback)
            call.correctionDelayMs = 2_000
            call.burooj.says("Otto, I checked, use my correction", 24_000, 24_800)
            call.run(untilMs = 26_000)
            val queued = call.actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }.last()
            assertEquals(correction, queued.text)
            assertTrue(queued.correction != null)
            assertEquals(listOf(original), call.backend.received.map { it.text })
            if (update != null) call.at(26_100) { CallEvent.Run(it, update) }
            call.run(untilMs = 45_000)
            if (update?.botId == "otto") {
                assertEquals(listOf(original), call.backend.received.map { it.text })
                assertEquals(mapOf("original" to 1), call.backend.effects)
            } else {
                call.checkDispatch(original, correction)
                assertEquals(mapOf("original" to 1, "new" to 1), call.backend.effects)
            }
            assertTrue(!checkNotNull(queued.correction).admit())
        }
    }

    @Test fun aContradictoryFinishRetiresReuseBeforeOrAfterTheOfferPlays() {
        // Before the name, during synthesis, after playback and during the spoken confirmation.
        for (fallback in listOf(false, true)) for (at in listOf(10_000L, 12_200L, 23_500L, 24_500L)) {
            val call = heldUntilName(correction, "Sent.", fallback = fallback)
            val stop = RunEvent.TurnCompleted("otto", "t_1", "finished-turn-1", "interrupted", seq = 81)
            call.at(at) { CallEvent.Run(it, stop) }
            call.at(at + 50) { CallEvent.Run(it, stop.copy(outcome = "success", seq = 82)) }
            call.burooj.says("Otto, I checked, use my correction", 24_000, 24_800)
            call.run(untilMs = 45_000)
            val reports = call.transcript.filter { it.speaker == Speaker.Bot("otto") && it.at > 11_500 }
            if (at < 20_000) {
                assertEquals(listOf(Corrections.finished(null) + " " + Corrections.askAgain(otto)), reports.map { it.text })
            } else {
                assertTrue(reports.any { "use my correction" in it.text })
            }
            call.checkDispatch(original)
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(mapOf("original" to 1), call.backend.effects)
        }
    }

    @Test fun aHeldChangeNeedsTheSameRunWhenTheCallerNamesTheBot() {
        val client = "finished-turn-1"
        val rival = RunEvent.TurnStarted("otto", "other", client)
        val other = RunEvent.TurnStarted("otto", "other", "another")
        val finish = RunEvent.TurnCompleted("otto", "other", client, "success")
        val claims = listOf(
            emptyList(), listOf(RunEvent.BackendRestarted("otto")),
            listOf(rival), listOf(RunEvent.TurnStarted("otto", "t_1", "other")),
            listOf(finish), listOf(RunEvent.TurnCompleted("otto", "t_1", "other", "success")),
            listOf(rival, other), listOf(other, rival), listOf(finish, other), listOf(other, finish),
            listOf(rival, other, RunEvent.TurnStarted("otto", "t_1", client)),
        )
        for (fallback in listOf(false, true)) for (sequence in claims) {
            val call = heldUntilName(correction, "Sent.", fallback = fallback)
            sequence.forEachIndexed { index, claim -> call.at(10_000L + index * 100) { CallEvent.Run(it, claim) } }
            call.burooj.says("Otto, I checked, use my correction", 24_000, 24_800)
            call.run(untilMs = 45_000)
            assertEquals(fallback, call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) })
            assertEquals(1, call.speaker.spoken.count { it.at < 10_000 && it.text == "Sent." })
            assertTrue(call.backend.stopped.isEmpty())
            val reports = call.speaker.spoken.filter { it.at > 11_500 }.map { it.text }
            if (sequence.isEmpty()) {
                assertTrue(reports.any { it.startsWith(Corrections.FINISHED) && "use my correction" in it })
                call.checkDispatch(original, correction)
                assertEquals(mapOf("original" to 1, "new" to 1), call.backend.effects)
            } else {
                assertTrue(Corrections.UNKNOWN in reports)
                assertTrue(reports.any { it.startsWith(Corrections.RECOVERY) })
                assertTrue(reports.none { "finished" in it || "use my correction" in it })
                call.checkDispatch(original)
                assertEquals(mapOf("original" to 1), call.backend.effects)
            }
        }
    }

    private fun claimAfterDone(
        words: String, reply: String, ordinary: Boolean = false, delay: Long = 100, failure: ScriptedSpeaker.Failure? = null,
    ) {
        val call = heldUntilName(words, reply, delay, failure).apply {
            if (!ordinary) {
                at(17_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "old", "send the email", turnId = "t_1")) }
                at(17_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "other", "set a timer", turnId = "timer")) }
            }
        }
        call.run(untilMs = 10_900)
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) })
        assertEquals(listOf(original), call.backend.received.map { it.text })
        val acknowledgement = if (reply.isEmpty() || failure != null) "The original run finished. I can't tell which changes took effect."
            else "That one had already finished before I could stop it."
        assertTrue(call.speaker.spoken.none { it.text.startsWith(acknowledgement) })
        val plays = if (failure == ScriptedSpeaker.Failure.FinishedUnheard) 0 else 1
        if (reply.isNotEmpty()) assertEquals(plays, call.speaker.spoken.count { it.text == reply })
        else assertTrue(call.actions.any { it.value is CallAction.NoAnswer })
        call.run(untilMs = 35_000)
        if (ordinary) call.checkDispatch(original, words) else call.checkDispatch(original)
        assertEquals(listOf(original, words), call.localWords())
        assertEquals(if (ordinary) mapOf("original" to 1, "new" to 1) else mapOf("original" to 1), call.backend.effects)
        assertTrue(call.backend.stopped.isEmpty())
        assertEquals(if (ordinary) 0 else 1, call.speaker.spoken.count { it.text.startsWith(acknowledgement) })
        if (reply.isNotEmpty()) assertEquals(plays, call.speaker.spoken.count { reply in it.text })
        if (!ordinary) assertEquals(listOf("Otto wants to set a timer. Approve it on the phone."),
            call.speaker.spoken.map { it.text }.filter { "wants to" in it })
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun heldChangeAfterUnheardReply() = claimAfterDone(correction, "Sent.", failure = ScriptedSpeaker.Failure.FinishedUnheard)
    @Test fun heldChangeAfterCutReply() = claimAfterDone(correction, "I sent the report to Sam.", failure = ScriptedSpeaker.Failure.CutOff)
    @Test fun heldCancelAfterReply() = claimAfterDone("scratch that", "Sent.")
    @Test fun heldCancelAfterSilentCompletion() = claimAfterDone("scratch that", "")
    @Test fun heldChangeAfterReply() = claimAfterDone(correction, "Sent.")
    @Test fun heldChangeAfterSilentCompletion() = claimAfterDone(correction, "")
    @Test fun cancelCompletedBeforeHold() = claimAfterDone("scratch that", "Sent.", delay = 3_700)
    @Test fun changeCompletedSilentlyBeforeHold() = claimAfterDone(correction, "", delay = 3_700)
    @Test fun ordinaryClaimAfterReply() = claimAfterDone("what time is it", "Sent.", ordinary = true)
}
