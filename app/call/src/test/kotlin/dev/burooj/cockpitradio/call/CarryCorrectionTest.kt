package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reusing the words and approving the resulting work are separate decisions. */
class CarryCorrectionTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val original = "Otto, email Sam the report"
    private val change = "Otto, actually, email Alex instead"
    private val use = "Otto, I checked, use my correction"

    @Test fun freshYesApprovesOnlyAlexOnce() = answer(approve = true)
    @Test fun mumbleReasksAndNoDeniesOnlyAlex() = answer(approve = false)
    @Test fun lockedStartCannotApproveAfterUnlock() = answer(approve = true, locked = true)

    private fun answer(approve: Boolean, locked: Boolean = false) {
        val (call, heard) = stopped(locked)
        val confirm = heard + 2_000
        call.say(use, confirm)
        if (locked) call.at(confirm + 8_000) { CallEvent.PhoneLocked(it, locked = false) }
        if (!approve) call.say("um", confirm + 10_000)
        call.say(if (approve) "yes" else "no", confirm + 19_000)
        call.run(untilMs = confirm + 18_999)

        val turns = listOf("otto" to original, "otto" to change)
        assertEquals(turns, call.backend.received.map { it.botId to it.text })
        // A named turn can pass the open gate locally. If it needs a verdict it must wait for it.
        val sent = call.backend.received.last().at
        assertTrue(sent >= confirm + 800)
        val checked = call.actions.filter { it.at >= confirm }.mapNotNull { it.value as? CallAction.AskJudge }
        for (ask in checked.filter { it.question is JudgeQuestion.Addressed }) assertTrue(call.events.any {
            it is CallEvent.JudgeAnswered && it.questionId == ask.questionId &&
                it.at <= sent && (it.answer as? JudgeAnswer.Addressed)?.botId == "otto"
        })
        val prompt = call.speaker.spoken.single { it.text.startsWith("Otto wants to send the report to Alex.") }
        assertEquals(locked, "on the phone" in prompt.text)
        assertEquals(!approve, call.speaker.spoken.any { "was that a yes or a no" in it.text && "Alex" in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.effects.isEmpty())

        call.run(untilMs = confirm + 30_000)
        val answers = if (locked) emptyList() else listOf(CallAction.AnswerApproval("otto", "a_t_2", approve))
        assertEquals(answers, call.backend.cardAnswers)
        assertEquals(if (approve && !locked) mapOf("Alex" to 1) else emptyMap(), call.backend.effects)
        assertEquals(turns, call.backend.received.map { it.botId to it.text })
        assertEquals(1, call.speaker.spoken.count { "send the report to Sam" in it.text })
        assertEquals(turns, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.let { send -> send.bot.id to send.text } })
    }

    @Test fun aQuestionCannotReleaseSavedWords() {
        val (call, heard) = stopped(askAgain = false)
        call.say("$use?", heard + 2_000)
        call.run(untilMs = heard + 15_000)
        assertEquals(emptyMap<String, Int>(), call.backend.effects)
        call.checkNoReuse(heard)
    }

    @Test fun aQuestionInEitherHalfOfTheInstructionStaysLocal() {
        for (first in listOf(true, false)) {
            val (call, heard) = stopped(askAgain = false)
            call.say(if (first) "Otto, I checked?" else "Otto, I checked", heard + 1_000, complete = false)
            call.say(if (first) "use my correction" else "use my correction?", heard + 2_500)
            call.checkNoReuse(heard)
        }
    }

    @Test fun aPauseInsideOneVerifiedConfirmationKeepsTheChange() {
        val (call, heard) = stopped(askAgain = false)
        call.say("Otto, I checked", heard + 1_000, complete = false)
        call.say("use my correction", heard + 2_500)
        call.run(untilMs = heard + 3_299)
        assertEquals(listOf(original), call.backend.received.map { it.text })
        call.run(untilMs = heard + 15_000)
        assertEquals(listOf("otto" to original, "otto" to change), call.backend.received.map { it.botId to it.text })
        assertEquals(mapOf("Alex" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun anotherVoiceBetweenTheTwoHalvesBreaksTheConfirmation() {
        val (call, heard) = stopped(askAgain = false)
        call.say("Otto, I checked", heard + 1_000, complete = false)
        call.say("just a minute", heard + 2_500, OwnVoice.SomeoneElse)
        call.say("use my correction", heard + 4_000)
        call.checkNoReuse(heard)
    }

    @Test fun aFinishedHalfInstructionDoesNotStartAnyWork() {
        val (call, heard) = stopped(askAgain = false)
        call.say("Otto, I checked", heard + 1_000)
        call.say("use my correction", heard + 4_000)
        call.checkNoReuse(heard)
    }

    @Test fun aCompletedNameCannotSupplyTheAddressForTheNextTurn() {
        val (call, heard) = stopped(askAgain = false)
        call.say("Otto", heard + 1_000)
        call.say("I checked, use my correction", heard + 2_500)
        call.checkNoReuse(heard)
    }

    @Test fun aMarkOnTheConfirmedTurnCannotCopyTheCarriedRequest() = markedConfirmation(split = false)
    @Test fun aPauseInTheConfirmationDoesNotExposeTheCarriedRequest() = markedConfirmation(split = true)

    private fun markedConfirmation(split: Boolean) {
        val (call, heard) = stopped(askAgain = false)
        if (split) {
            call.say("Otto, I checked", heard + 1_000, complete = false)
            call.say("use my correction", heard + 2_500)
        } else call.say(use, heard + 1_000)
        call.say("Radio, that felt off", heard + 9_000)
        call.say("Include what we just said", heard + 12_000)
        call.run(untilMs = heard + 22_000)
        assertEquals(listOf(original, change), call.backend.received.map { it.text })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertEquals("carry-turn-2", mark.turnId)
        assertTrue(listOf(original, change, "use my correction").none { it in mark.toString() })
        assertTrue(call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }.single().allowed)
        // The call screen has the caller's actual words. The gateway payload is a different, earlier line.
        val caller = call.transcript.filter { it.speaker == Speaker.Burooj && it.turnId == mark.turnId }
        assertEquals(use.replace(",", ""), caller.single().text.replace(",", ""))
        assertTrue(call.transcript.none { it.turnId == mark.turnId && it.text == change })
    }

    @Test fun expiredConfirmationAloneCannotReuseTheWords() {
        val (call, heard) = stopped()
        call.say(use, heard + 12_001)
        call.checkNoReuse(heard)
    }

    @Test fun anotherVoiceRetiresTheOfferEvenForALaterVerifiedCommand() {
        val (call, heard) = stopped()
        call.say(use, heard + 1_000, OwnVoice.SomeoneElse)
        call.say(use, heard + 4_000)
        call.checkNoReuse(heard)
    }

    @Test fun anExactReplayAfterTheNewJobFinishesCannotSendAgain() {
        // No second card can mask a replay. A duplicate dispatch would run its own fake job.
        val (call, heard) = stopped(askAgain = false)
        call.backend.works("otto", "duplicate", effectAfterMs = 300)
        call.say(use, heard + 1_000)
        call.say(use, heard + 9_000)
        call.run(untilMs = heard + 8_999)
        assertEquals(mapOf("Alex" to 1), call.backend.effects)
        assertTrue(call.events.any { it is CallEvent.Run && (it.event as? RunEvent.TurnCompleted)?.turnId == "t_2" })
        call.run(untilMs = heard + 25_000)
        assertEquals(listOf(original, change), call.backend.received.map { it.text })
        assertEquals(mapOf("Alex" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun aNewCardCannotTakeTheCommandAsAnAnswerOrReleaseTheOldChange() {
        val (call, heard) = stopped()
        call.at(heard + 500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "timer", "set a timer", turnId = "other")) }
        call.say(use, heard + 5_000)
        call.run(untilMs = heard + 7_999)
        assertTrue(call.speaker.spoken.any { "set a timer. Yes or no?" in it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
        call.at(heard + 8_000) { CallEvent.Run(it, RunEvent.CardClosed("otto", "timer")) }
        call.say(use, heard + 9_000)
        call.checkNoReuse(heard)
    }

    @Test fun aRestartVoidsAnOfferThatPlayedThrough() {
        val (call, heard) = stopped()
        call.at(heard + 500) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
        call.say(use, heard + 2_000)
        call.checkNoReuse(heard)
    }

    @Test fun aBareClaimCannotReleaseIt() {
        val (call, heard) = stopped()
        call.say("I checked, use my correction", heard + 1_000)
        call.say("Otto", heard + 4_000)
        call.checkNoReuse(heard)
    }

    @Test fun interruptedReportCannotInviteReuse() {
        val (call, cut) = stopped(cutReport = true)
        call.say(use, cut + 2_000)
        call.checkNoReuse(cut)
    }

    @Test fun endBeforeAdmissionCannotReleaseTheProposal() {
        val (call, heard) = stopped()
        call.say(use, heard + 1_000)
        call.at(heard + 2_000) { CallEvent.EndRequested(it) }
        call.checkNoReuse(heard)
        assertTrue(call.actions.any { it.value is CallAction.EndCall })
    }

    private fun CallTimeline.checkNoReuse(after: Long) {
        run(untilMs = after + 25_000)
        assertEquals(listOf(original), backend.received.map { it.text })
        assertEquals(listOf("carry-turn-1"), backend.stopped.map { it.second })
        assertEquals(listOf(original), actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertTrue(backend.cardAnswers.isEmpty() && backend.effects.isEmpty())
    }

    @Test fun aSecondRunBeforeFirstAudioRevokesTheStopAndReuseOffer() {
        for (claim in listOf(RunEvent.TurnStarted("otto", "rival", "carry-turn-1"),
            RunEvent.TurnCompleted("otto", "rival", "carry-turn-1", "success"),
            RunEvent.TurnStarted("otto", "t_1", "other"),
            RunEvent.TurnCompleted("otto", "t_1", "other", "success"))) {
            val call = changing(locked = false, askAgain = false, cutReport = false)
            call.backend.stopAnswerLost = true
            call.run(untilMs = 13_000)
            call.speaker.firstAudioMs = 4_000
            call.run(untilMs = 16_500)
            val notice = call.actions.mapNotNull { it.value as? CallAction.Speak }.single {
                it.text.startsWith(Corrections.STOPPED)
            }
            assertTrue("use my correction" in notice.text)
            call.at(17_000) { CallEvent.Run(it, claim) }
            call.run(untilMs = 17_100)
            assertTrue(!notice.beginPlayback())
            val warning = Corrections.UNKNOWN + " " + Corrections.askAgain(otto)
            call.run(untilMs = 33_000)
            assertEquals(1, call.transcript.count { it.text == warning })
            assertTrue(call.transcript.none { it.text == notice.text })
            assertTrue(call.events.filterIsInstance<CallEvent.Playback>().none {
                it.utteranceId == notice.utteranceId && it.state == PlaybackState.Started
            })
            call.say(use, 34_000)
            call.checkNoReuse(34_000)
        }
    }

    private fun changing(locked: Boolean, askAgain: Boolean, cutReport: Boolean) =
        CallTimeline(CallEngine("carry")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == change) 3_700L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto, CallBot("rose", "Rose", voice = "synthetic")), ownVoice = true,
                startedLocked = locked, protectDirect = true) }
            ticks(untilMs = 90_000)
            backend.works("otto", "Sam", asks = "send the report to Sam")
            backend.works("otto", "Alex", effectAfterMs = 300, asks = if (askAgain) "send the report to Alex" else null)
            if (cutReport) speaker.fails(ScriptedSpeaker.Failure.CutOff) { it.startsWith("Stopped that one.") }
            burooj.says(original, 1_000, 1_800)
            burooj.says(change, 9_000, 9_800)
            burooj.says("yes", 11_000, 11_600) // Old prompt, with the change awaiting admission.
            at(16_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send the report to Sam", turnId = "t_1")) }
        }

    private fun stopped(locked: Boolean = false, askAgain: Boolean = true, cutReport: Boolean = false): Pair<CallTimeline, Long> {
        val call = changing(locked, askAgain, cutReport).run(untilMs = 19_000)
        assertEquals(listOf("carry-turn-1"), call.backend.stopped.map { it.second })
        val terminal = call.events.filterIsInstance<CallEvent.Run>().single {
            it.event == RunEvent.TurnCompleted("otto", "t_1", null, "interrupted")
        }
        assertTrue(call.speaker.spoken.any { it.at < 9_000 && "send the report to Sam" in it.text })
        val report = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { it.text.startsWith("Stopped that one.") }
        assertEquals("Stopped that one. Anything already done stays done. I didn't send the change. Check first. To send the change, say my name and, I checked, use my correction.", report.text)
        val starts = call.events.filterIsInstance<CallEvent.Playback>().single {
            it.utteranceId == report.utteranceId && it.state == PlaybackState.Started
        }
        assertTrue(starts.at >= terminal.at)
        val duration = if (cutReport) 1_000L else report.text.length * call.speaker.msPerChar
        call.run(untilMs = starts.at + duration)
        val end = if (cutReport) PlaybackState.Stopped else PlaybackState.Finished
        val endedAt = call.events.filterIsInstance<CallEvent.Playback>().single {
            it.utteranceId == report.utteranceId && it.state == end
        }.at
        assertEquals(listOf(original), call.backend.received.map { it.text })
        assertEquals(1, call.transcript.count { it.speaker == Speaker.Burooj && it.text == change })
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.effects.isEmpty())
        return call to endedAt
    }

    private fun CallTimeline.say(words: String, from: Long, voice: OwnVoice = OwnVoice.Burooj, complete: Boolean = true) {
        val pause = if (complete) TurnModelSays.Complete else TurnModelSays.Incomplete
        burooj.stretch(words, from, from + 800, pause, voice).forEach { (time, make) -> at(time, make) }
    }
}
