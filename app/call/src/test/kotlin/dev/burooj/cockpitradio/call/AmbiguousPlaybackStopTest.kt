package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stopping a spoken answer gives no clue which of two unrelated jobs to cancel. */
class AmbiguousPlaybackStopTest {
    @Test fun aDelayedInterruptionPreservesTheQualifiedSend() =
        interrupt("Otto, no wait, send the report to Alex instead", delay = 3_700, change = true,
            original = "Otto, send the report to Sam", second = "Otto, send the report on taxes to Sam")

    @Test fun aNegatedStopCutsOnlyTheSound() = interrupt("Otto, don’t stop the email")
    @Test fun aNegatedStopBeforeTheVerdict() = interrupt("Otto, don't", next = "stop the email", delay = 3_700)
    @Test fun aNegatedStopAfterTheVerdict() = interrupt("Otto, do not", next = "stop the email")
    @Test fun aCompleteVerdictCannotUndoDont() = interrupt("don't", next = "stop the email, Otto", complete = true)
    @Test fun aCompleteVerdictCannotSendTheFirstHalf() = interrupt("Otto, don't", next = "stop the email", complete = true)
    @Test fun aDelayedVerdictCannotUndoDont() = interrupt("don't", next = "stop the email, Otto", complete = true, delay = 3_700)
    @Test fun aFinishedNegationCannotAddressAnAside() = interrupt("Otto, don't", next = aside, complete = true)
    @Test fun aReplayedNegationCannotAddressAnAside() = interrupt("Otto, don't", next = aside, complete = true, delay = 3_700)
    @Test fun noWaitStop() = interrupt("Otto, no wait, stop")
    @Test fun waitNoStopPolitely() = interrupt("Otto, wait no, stop, thank you")
    @Test fun stopAfterTheCut() = interrupt("Otto, no wait", next = "stop")
    @Test fun stopBeforeTheVerdict() = interrupt("Otto, no wait", next = "stop", delay = 3_700)
    @Test fun explicitStopNamesTheOlderJob() = interrupt("Otto, no wait, stop the email", change = true)
    @Test fun theOldRecipientMustMatchDuringPlayback() = interrupt("Otto, no wait, email Alex instead of Taylor")
    @Test fun theOldRecipientMustMatchAcrossAPause() =
        interrupt("Otto, no wait", next = "email Alex instead of Taylor", delay = 3_700)
    @Test fun theOldRecipientSurvivesAPlaybackStop() =
        interrupt("Otto, no wait, email Alex instead of Sam", change = true)
    @Test fun aConflictingEmailOverPlaybackLeavesTheReportRunning() =
        interrupt("Otto, don't email Alex the invoice, email Lee the invoice instead")
    @Test fun noCancelCannotStartAReplacementOverPlayback() =
        interrupt("Otto, cancel the email", change = true)
    @Test fun aQuestionCannotStopAnEmail() = interrupt("Otto, no wait, email Alex instead?")
    @Test fun aSplitQuestionCannotStopAnEmail() = interrupt("Otto, no wait", next = "email Alex instead?", delay = 3_700)
    @Test fun emailNamesTheOlderJob() = interrupt("Otto, no wait, email Alex instead", change = true)
    @Test fun splitEmailNamesTheOlderJob() = interrupt("Otto, no wait", next = "email Alex instead", change = true)

    private val aside = "your parcel goes downstairs"
    private val email = "Otto, email Sam the report"
    private val timerForSam = "Otto, set a timer for Sam"
    @Test fun plainStopKeepsTheAction() = interrupt("Otto, stop the email", change = true, second = timerForSam)
    @Test fun aSharedRecipientIsNotTheAction() = interrupt("Otto, no wait, stop the email to Sam", change = true, second = timerForSam)
    @Test fun twoIdenticalEmailsNeedClarification() = interrupt("Otto, stop the email", second = email)

    private val stopSam = "Otto, stop sending the email to Sam"
    private val taylor = "Otto, email Taylor the report"
    private val sendInvoice = "Otto, wait, email Alex the invoice instead"
    @Test fun aPlaybackCutCannotDropTheDocument() =
        interrupt(sendInvoice, second = null, original = taylor, clarify = true)
    @Test fun aPlaybackCutKeepsTheMatchingDocument() =
        interrupt(sendInvoice, original = "Otto, email Sam the invoice", second = email, change = true)
    @Test fun aSplitChangeKeepsTheDocument() =
        interrupt("Otto, no wait", next = "email Alex the invoice instead", delay = 3_700, clarify = true)

    @Test fun aPlainTimerChangeOverPlaybackStopsOnlyTheTimer() =
        interrupt("Otto, set the timer for five minutes instead", original = "Otto, set the timer for ten minutes",
            second = email, change = true)

    @Test fun aQuestionAfterThePlaybackStopKeepsItsPunctuation() =
        interrupt("Otto, wait, email Alex instead？", second = null, clarify = true)

    @Test fun aReportQualifierSurvivesPlayback() =
        interrupt("Otto, no wait, use Alex for the report on taxes instead", second = null, clarify = true)
    @Test fun aSplitCorrectionCanIdentifyTheFullReport() =
        interrupt("Otto, no wait", next = "use Alex for the report on taxes instead", delay = 3_700,
            original = "Otto, email Sam the report on taxes", second = email, change = true)

    @Test fun aReportYearSurvivesPlayback() =
        interrupt("Otto, no wait, make the report for 2027 instead", second = null, clarify = true)
    @Test fun aSplitYearSelectsOnlyTheAnnualReport() =
        interrupt("Otto, no wait", next = "make the report for 2027 instead", delay = 3_700,
            original = "Otto, email Sam the report for 2027", second = email, change = true)

    private val dentistVisit = "Otto, check the dentist appointment on Thursday"
    private val rentPayment = "Otto, check the rent payment on Friday"
    private val newDay = "check the dentist appointment on Friday instead"
    @Test fun theAppointmentSurvivesASplitChangeOfDay() =
        interrupt("Otto, no wait", next = newDay, original = dentistVisit, second = rentPayment, delay = 3_700, change = true)
    @Test fun theDayCannotSelectAPaymentOverPlayback() =
        interrupt("Otto, $newDay", original = rentPayment, second = null, clarify = true)

    private val rent = "Otto, set a reminder for rent"
    private val dentist = "Otto, set a reminder for the dentist"
    @Test fun aDifferentReminderOverPlaybackLeavesRentAlone() =
        interrupt("Otto, no wait, set a reminder for the dentist instead", original = rent, second = null, clarify = true)
    @Test fun aSplitReminderChangeStopsOnlyTheMatchingJob() =
        interrupt("Otto, no wait", next = "set a reminder for rent instead", original = rent,
            second = dentist, delay = 3_700, change = true)

    private val plain = "Otto, email Alex instead of Sam"
    @Test fun plainChangeOverSpeechCannotStartASecondEmail() =
        interrupt(plain, original = taylor, second = null, clarify = true)
    @Test fun plainChangeAfterHoldOnCannotStartASecondEmail() =
        interrupt("Otto, hold on, email Alex instead of Sam", original = taylor, second = null, clarify = true)
    @Test fun plainChangeOverSpeechKeepsTheTarget() = interrupt(plain, second = taylor, change = true)
    @Test fun plainChangeAfterASpeechStopKeepsTheTarget() =
        interrupt("Otto, stop, email Alex instead of Sam", second = taylor, change = true)
    @Test fun plainChangeWithADelayedVerdictKeepsTheTarget() =
        interrupt("Otto, email Alex", next = "instead of Sam", second = taylor, delay = 3_700, change = true)

    private val repeated = "Otto, stop, stop sending the email to Sam"
    @Test fun twoStopsCannotStartWork() = interrupt(repeated, second = null, original = taylor, clarify = true)
    @Test fun twoStopsKeepTheNamedJob() = interrupt(repeated, second = taylor, change = true)
    @Test fun repeatedStopWithoutCommas() =
        interrupt("Otto stop stop stop the email to Sam", second = taylor, change = true, delay = 3_700)
    @Test fun aRepeatedStopQuestionCannotCancel() = interrupt("$repeated?", second = taylor, clarify = true)
    @Test fun repeatedStopWithFiller() =
        interrupt("Otto, stop, please stop sending the email to Sam", second = taylor, change = true)
    @Test fun aRepeatedPauseKeepsTheJob() =
        interrupt("Otto, wait wait, stop sending the email to Sam", second = taylor, change = true)
    @Test fun aRepeatAfterAPauseCannotStartWork() =
        interrupt("Otto, wait, stop stop sending the email to Sam", original = taylor, clarify = true)
    @Test fun aNegatedRepeatCannotCancel() = interrupt("Otto, don't stop stop sending the email to Sam")
    @Test fun repeatedSpeechStopLeavesJobsAlone() = interrupt("Otto, stop stop talking")
    @Test fun aStopCannotBecomeASend() = interrupt(stopSam, second = null, original = taylor, clarify = true)
    @Test fun anExplicitRecipientCanIdentifyTheSend() = interrupt(stopSam, second = taylor, change = true)
    @Test fun aDelayedStopCannotBecomeASend() = interrupt(stopSam, delay = 3_700, original = taylor, clarify = true)
    @Test fun insteadDoesNotEraseTheRecipient() =
        interrupt("Otto, cancel that email to Sam instead", original = taylor, clarify = true)
    @Test fun anUnclearStopDoesNotLoseItsVerb() = interrupt("Otto, stop emailing Taylor", clarify = true)
    @Test fun anUnclearSubjectNeedsClarification() = interrupt("Otto, stop sending the invoice", clarify = true)
    @Test fun anAddressInsideAStopCannotPickAnotherRecipient() =
        interrupt("Otto, stop sending the email to Sam Jones", clarify = true)

    @Test fun silentCompletionDuringAnInterruptionCannotStartAReplacement() =
        interrupt("Otto, no wait, email Alex instead", second = null, delay = 3_700, finishDuringSpeech = true)
    @Test fun silentCompletionCannotTransferTheCorrectionToAnotherEmail() =
        interrupt("Otto, no wait, email Alex instead", second = "Otto, email Lee the invoice",
            delay = 3_700, finishDuringSpeech = true, clarify = true)
    @Test fun silentCompletionDuringASplitCorrectionCannotStartAReplacement() =
        interrupt("Otto, no wait", next = "email Alex instead", second = null, delay = 3_700, finishDuringSpeech = true)

    private fun interrupt(first: String, next: String? = null, delay: Long = 100, change: Boolean = false,
                          second: String? = "Otto, set a timer", complete: Boolean = false,
                          original: String = email, clarify: Boolean = false, finishDuringSpeech: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val otherEffect = "other job"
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
            if (finishDuringSpeech) backend.works("otto", "email", effectAfterMs = 10_000, reply = "")
            else backend.works("otto", "email", effectAfterMs = 22_000)
            if (second != null) backend.works("otto", otherEffect, effectAfterMs = 22_000)
            backend.answers("otto", route)
            backend.works("otto", "unexpected replacement", effectAfterMs = 500)
            burooj.says(original, 1_000, 1_800)
            if (second != null) burooj.says(second, 3_500, 4_300)
            burooj.says(question, 6_000, 6_800)
            burooj.says(first, 10_500, 11_200, if (next == null || complete) TurnModelSays.Complete else TurnModelSays.Incomplete)
            if (next != null) burooj.says(next, 12_100, 12_900)
        }.run(untilMs = 40_000)

        val reply = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { it.text == route }
        val playback = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == reply.utteranceId }
        assertEquals(listOf(PlaybackState.Started, PlaybackState.Stopped), playback.map { it.state })
        assertTrue(playback.first().at < 10_500 && playback.last().at >= 11_200)
        if (finishDuringSpeech) {
            val done = call.events.filterIsInstance<CallEvent.Run>().single {
                (it.event as? RunEvent.TurnCompleted)?.turnId == "t_1"
            }
            assertTrue(done.at in 11_201L until playback.last().at)
        }
        val effects = buildMap {
            if (!change) put("email", 1)
            if (second != null) put(otherEffect, 1)
        }
        assertEquals(effects, call.backend.effects)
        assertEquals(if (change) listOf("pause-turn-1") else emptyList(), call.backend.stopped.map { it.second })
        val expected = listOfNotNull(original, second, question)
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(expected, call.backend.received.map { it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
        if (finishDuringSpeech && second == null) assertEquals(1, call.speaker.spoken.count {
            it.text.startsWith("The original run finished. I can't tell which changes took effect.")
        })
        if (next == aside) assertTrue(call.transcript.none { aside in it.text })
        if ("stop sending" in first || "stop the email" in first || "cancel the email" in first) assertTrue(call.speaker.spoken.none { "use my correction" in it.text.lowercase() })
        // Only a local clarification can play between the interruption and the first job finishing.
        if (clarify || second == email || first.endsWith("?") || next?.endsWith("?") == true) assertTrue(call.events.any {
            it is CallEvent.Playback && it.state == PlaybackState.Started && it.at in 11_200L until 24_000L
        })
    }
}
