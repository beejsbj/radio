package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A question can share words with a running job. Even a new send can interrupt that job. */
class AmbiguousCorrectionTest {
    private val email = "Otto, email Alex the report"
    private val timer = "Otto, set a timer"
    private val invoice = "Otto, email Sam the invoice"

    @Test fun insteadInsideAQuestionCannotSelectATrain() =
        ask("Otto, tell me why Sam chose to instead take the train.", first = "Otto, tell Lee about the train")
    @Test fun aFullWidthQuestionCannotSelectAnEmail() = ask("Otto, email Alex instead？")
    @Test fun anArabicQuestionMarkCannotSelectAnEmail() = ask("Otto, email Alex instead؟")

    private val plainSend = "Otto, send the report to Sam"
    private val taxSend = "Otto, send the report on taxes to Sam"
    private val changeSend = "Otto, actually send the report to Alex instead"
    @Test fun theCategoryCannotIdentifyTheTaxReport() = ask(changeSend, first = taxSend)
    @Test fun onlyThePlainReportChangesRecipient() = ask(changeSend, taxSend, first = plainSend, stopFirst = true)
    @Test fun twoPlainReportsNeedClarification() = ask(changeSend, "Otto, send the report to Lee", first = plainSend)
    @Test fun theSameObjectRuleAppliesToOtherSends() =
        ask("Otto, actually send the message to Alex instead", first = "Otto, send the message about rent")
    @Test fun aBareReportReferenceCannotCancelAQualifiedSend() = ask("Otto, cancel the report", first = taxSend)

    private val year = "Otto, actually make the report for 2027 instead"
    private val annual = "Otto, email Alex the report for 2027"
    @Test fun aYearCannotIdentifyAPlainReport() = ask(year)
    @Test fun aYearLeavesThePlainReportAndTimerAlone() = ask(year, timer)
    @Test fun aYearSelectsOnlyTheQualifiedReport() = ask(year, email, first = annual, stopFirst = true)
    @Test fun aYearDistinguishesTwoReports() =
        ask(year, "Otto, email Alex the report for 2026", first = annual, stopFirst = true)
    @Test fun aDuplicateAnnualReportNeedsClarification() =
        ask(year, "Otto, email Lee the report for 2027", first = annual)
    @Test fun wordsAfterForCannotBeGuessedToBeRecipients() =
        ask("Otto, actually make the report for payroll instead")
    @Test fun aNameCanBePartOfTheTitleToo() = ask("Otto, actually make the report for Alex instead", first = sam)
    @Test fun anExplicitRecipientChangeCanStillIdentifyThePlainReport() =
        ask("Otto, actually use Alex for the report instead", annual, first = sam, stopFirst = true)

    private val taxes = "Otto, email Sam the report on taxes"
    private val useAlex = "Otto, no wait, use Alex for the report on taxes instead"
    @Test fun aQualifiedReportCannotStopAnUnqualifiedOne() = ask(useAlex, first = sam)
    @Test fun theWholeDocumentCanIdentifyTheJob() = ask(useAlex, sam, first = taxes, stopFirst = true)
    @Test fun anExtraQualifierCannotNameTheSameJob() = ask(useAlex, first = "$taxes for June")
    @Test fun duplicateReportsNeedClarification() = ask(useAlex, first = taxes, second = "Otto, email Lee the report on taxes")
    @Test fun useCannotIgnoreARecipientsName() =
        ask("Otto, use Alex for the email to Sam instead", first = taylor)
    @Test fun wrongRecipientLeavesTheOtherJobAloneToo() =
        ask("Otto, use Alex for the email to Sam instead", timer, first = taylor)
    @Test fun useCanIdentifyAnEmailByRecipient() =
        ask("Otto, use Alex for the email to Sam instead", taylor, first = sam, stopFirst = true)
    @Test fun makeCannotDiscardAQualifier() = ask("Otto, actually make the report on taxes for Lee", first = sam)
    @Test fun makePreservesTheEntireSubject() =
        ask("Otto, actually make the report on taxes instead", sam, first = taxes, stopFirst = true)
    @Test fun anAmbiguousEndingNeedsClarification() =
        ask("Otto, actually make the report on taxes for Lee", sam, first = taxes)
    @Test fun aMonthCannotDisappearFromTheTitle() =
        ask("Otto, actually make the report on taxes for June instead", first = taxes)
    @Test fun changeCannotDiscardAQualifier() = ask("Otto, actually change the report on taxes instead", first = sam)
    @Test fun aMessageNeedsItsOwnSubject() =
        ask("Otto, use Alex for the message about taxes instead", first = "Otto, send the message about rent")
    @Test fun aDifferentReportCannotStopASend() =
        ask(useAlex, first = "Otto, send the report on rent")
    @Test fun aDifferentRecipientCannotStopASend() =
        ask("Otto, use Alex for the message to Sam instead", first = "Otto, send the message to Taylor")
    @Test fun aFullMessageReferenceSelectsOnlyOneJob() =
        ask("Otto, use Alex for the message about taxes instead", "Otto, send the message about rent",
            first = "Otto, send the message about taxes", stopFirst = true)

    private val dentistVisit = "Otto, check the dentist appointment on Thursday"
    private val rentPayment = "Otto, check the rent payment on Friday"
    private val newDay = "Otto, no wait, check the dentist appointment on Friday instead"
    @Test fun theNewDayCannotSelectAnUnrelatedPayment() = ask(newDay, rentPayment, first = dentistVisit, stopFirst = true)
    @Test fun theDayAloneCannotSelectTheOnlyJob() = ask(newDay, first = rentPayment)
    @Test fun aChangeOfDayCanIdentifyAnAppointment() = ask(newDay, first = dentistVisit, stopFirst = true)
    @Test fun twoDaysForTheSameAppointmentNeedClarification() =
        ask(newDay, "Otto, check the dentist appointment on Monday", first = dentistVisit)
    @Test fun twoTypesOfAppointmentAreDifferent() =
        ask(newDay, first = "Otto, check the vet appointment on Friday")
    @Test fun twoPaymentsDoNotMatchJustBecauseTheyEndInPayment() =
        ask("Otto, check the rent payment instead", first = "Otto, check the mortgage payment")
    @Test fun aSharedOpeningCannotHideAnExtraQualifier() =
        ask("Otto, check the rent payment for June instead", first = "Otto, check the rent payment")
    @Test fun anotherActionCannotMatchOnTheLastWord() =
        ask("Otto, book the evening flight to London instead", first = "Otto, book the afternoon train to London")
    @Test fun aTimeOfDayCannotHideAnotherSubject() =
        ask("Otto, check the evening school pickup instead", first = "Otto, check the morning parcel pickup")
    @Test fun aSharedDayWithoutASubjectCannotChooseWork() =
        ask("Otto, check on Friday instead", first = "Otto, check on Thursday")

    private val ten = "Otto, set the timer for ten minutes"
    @Test fun aPlainDurationCorrectionCannotStartAnotherTimer() =
        ask("Otto, set the timer for five minutes instead", first = ten, stopFirst = true)
    @Test fun aDurationChangeWithAnOpeningMarker() =
        ask("Otto, actually, set the timer for five minutes instead", first = ten, stopFirst = true)
    @Test fun aPlainDurationQuestionCannotStopOrSend() = ask("Otto, set the timer for five minutes instead?", first = ten)
    @Test fun insteadWithoutAUniqueTimerStaysLocal() =
        ask("Otto, set the timer for five minutes instead", "Otto, set a timer", first = ten)
    @Test fun aDurationDoesNotIdentifyALabelledTimer() =
        ask("Otto, set the timer for five minutes instead", first = "Otto, set a timer for tea")
    @Test fun insteadChecksActionsBeyondSendingAndSetting() =
        ask("Otto, check the evening pickup instead", first = "Otto, check the morning pickup", stopFirst = true)
    @Test fun aDifferentSubjectCannotSlipThroughInstead() =
        ask("Otto, check the forecast instead", first = "Otto, check the morning pickup")

    private val rent = "Otto, set a reminder for rent"
    private val dentist = "Otto, set a reminder for the dentist"
    private val changeRent = "Otto, actually, set a reminder for rent instead"
    @Test fun aDifferentReminderLeavesRentAlone() = ask("Otto, actually, set a reminder for the dentist instead", first = rent)
    @Test fun aReminderCanMatchOnItsSubject() = ask(changeRent, first = rent, stopFirst = true)
    @Test fun twoRemindersCanBeToldApart() = ask(changeRent, dentist, first = rent, stopFirst = true)
    @Test fun sharedWordsCannotIdentifyTheReminder() = ask(changeRent, first = "Otto, set a reminder for rent insurance")
    @Test fun aReminderCanHaveTheSameSubjectTwice() =
        ask(changeRent, "Otto, set the reminder for rent", first = rent)
    @Test fun insteadStillRequiresTheRightReminder() = ask("Otto, set a reminder for the dentist instead", first = rent)
    @Test fun anAlarmCannotBorrowAnotherLabel() =
        ask("Otto, actually, set an alarm for the bus instead", first = "Otto, set an alarm for class")
    @Test fun aNamedTimerIsNotAnotherTimer() =
        ask("Otto, actually, set a timer for laundry instead", first = "Otto, set a timer for tea")
    @Test fun aDurationCanChangeAnUnlabelledTimer() =
        ask("Otto, actually, set the timer for fifteen minutes instead", first = "Otto, set a timer for ten minutes", stopFirst = true)
    @Test fun changingTheVerbStillRequiresTheReminderSubject() =
        ask("Otto, make the reminder for the dentist instead", first = rent)
    @Test fun aTimeCannotIdentifyAnUnrelatedReminder() =
        ask("Otto, use tomorrow for the reminder for the dentist instead", first = rent)

    private val taylor = "Otto, email Taylor the report"
    private val replaceSam = "Otto, no wait, email Alex instead of Sam"

    @Test fun theExplicitRecipientDoesNotMatchTheOnlyJob() = ask(replaceSam, first = taylor)
    @Test fun theRecipientSelectsOnlyOneOfTwoEmails() = ask(replaceSam, taylor, stopFirst = true, first = invoice)
    @Test fun theRecipientMayIdentifyASingleEmail() = ask(replaceSam, first = invoice, stopFirst = true)
    @Test fun twoJobsForTheSameRecipientAreAmbiguous() = ask(replaceSam, "Otto, email Sam", first = invoice)
    @Test fun anAddressInTheBodyIsNotTheRecipient() = ask(replaceSam, first = "Otto, email Taylor about Sam")
    @Test fun aLongerNameCannotMatchOnOneWord() = ask("$replaceSam Jones", first = invoice)
    @Test fun oneWordCannotIdentifyALongerOriginalName() = ask(replaceSam, first = "Otto, email Sam Jones the report")
    @Test fun theOldRecipientIsNotTheNewOne() = ask(replaceSam)
    @Test fun theObjectOfSendItCannotOverrideARecipient() =
        ask("Otto, actually, send it to Alex instead of Sam", first = taylor)
    @Test fun theObjectOfChangeCannotOverrideARecipient() =
        ask("Otto, change that email to Alex instead of Sam", first = taylor)
    @Test fun aRecipientQuestionCannotStopTheJob() = ask("$replaceSam?", first = invoice)

    private val sam = "Otto, email Sam the report"
    private val newInvoice = "Otto, actually email Alex the invoice instead"
    @Test fun aDifferentDocumentCannotSelectASoleEmail() = ask(newInvoice, first = taylor)
    @Test fun theDocumentCanIdentifyTheSoleEmail() = ask(newInvoice, first = invoice, stopFirst = true)
    @Test fun aDocumentCanSeparateTwoEmailsToSam() = ask(newInvoice, sam, first = invoice, stopFirst = true)
    @Test fun twoRecipientsWithTheSameDocumentNeedClarification() =
        ask(newInvoice, "Otto, email Taylor the invoice", first = invoice)
    @Test fun aMissingDocumentIsNotAMatch() = ask(newInvoice, first = "Otto, email Taylor")
    @Test fun anEmailAddressAndDocumentAreDifferent() = ask(newInvoice, first = "Otto, email Invoice the report")
    @Test fun aMentionInTheBodyIsNotTheDocument() = ask(newInvoice, first = "Otto, email Sam the report about the invoice")
    @Test fun aDifferentQualifierCannotSelectTheJob() =
        ask("Otto, actually email Alex the June report instead", first = "Otto, email Taylor the May report")
    @Test fun aMatchingQualifierCanIdentifyTheJob() =
        ask("Otto, actually email Alex the June report instead", first = "Otto, email Taylor the June report", stopFirst = true)
    @Test fun aDocumentBeforeTheRecipientMustAlsoMatch() =
        ask("Otto, actually email the invoice to Alex instead", first = taylor)
    @Test fun anUnclearDocumentCannotStopAReport() =
        ask("Otto, actually email Alex invoices instead", first = taylor)
    @Test fun aProposedSubjectCannotStopAnotherEmail() =
        ask("Otto, no wait, email Alex about the invoice", first = taylor)

    private val plain = "Otto, email Alex instead of Sam"
    @Test fun plainChangeCannotStartASecondEmail() = ask(plain, first = taylor)
    @Test fun plainChangeStopsTheNamedJob() = ask(plain, first = sam, stopFirst = true)
    @Test fun plainChangeDoesNotChooseBetweenTwoEmailsToSam() = ask(plain, invoice, first = sam)
    @Test fun plainChangeFindsTheOlderEmail() = ask(plain, taylor, first = sam, stopFirst = true)
    @Test fun plainChangeQuestionCannotStopOrSend() = ask("$plain?", first = sam)
    @Test fun plainChangeWithUnrecognisedRecipientNeedsClarification() = ask("$plain Jones", first = sam)
    @Test fun plainChangeWithANegationCannotStopOrSend() = ask("Otto, don’t email Alex instead of Sam", first = sam)
    @Test fun plainChangeWithADocumentMustMatchIt() = ask("Otto, email Alex the invoice instead", first = taylor)
    @Test fun plainChangeWithJustANewRecipientTargetsOneEmail() = ask("Otto, email Alex instead", first = sam, stopFirst = true)

    private val cancelSam = "Otto, cancel that email to Sam instead"
    @Test fun insteadCannotDropACancellationRecipient() = ask(cancelSam, first = taylor)
    @Test fun onlyTheNamedEmailStops() = ask(cancelSam, taylor, first = sam, stopFirst = true)
    @Test fun identicalRecipientsStillNeedClarification() = ask(cancelSam, invoice, first = sam)
    @Test fun anExtraQualifierCannotBeIgnored() =
        ask("Otto, cancel that email to Sam about travel instead", first = sam)
    @Test fun aPauseCannotEraseTheRecipient() = ask("Otto, wait, cancel that email to Sam instead", first = taylor)
    @Test fun aCancellationQuestionIsNotAnInstruction() = ask("$cancelSam?", first = sam)
    @Test fun aRepeatedCancellationMustStillMatch() = ask("Otto, stop stop sending the email to Sam", first = taylor)
    @Test fun aRepeatedCancellationTargetsOneJob() =
        ask("Otto, stop stop sending the email to Sam", taylor, first = sam, stopFirst = true)
    @Test fun stoppingASendKeepsTheRecipient() = ask("Otto, stop sending the email to Sam", first = taylor)
    @Test fun stoppingASendSelectsOnlyTheNamedJob() =
        ask("Otto, stop sending the email to Sam", taylor, first = sam, stopFirst = true)

    private val wrongEmail = "Otto, don't email Alex the invoice, email Lee the invoice instead"
    @Test fun conflictingEmailAndDocumentAreNotAStop() = ask(wrongEmail, first = sam)
    @Test fun aDifferentDocumentIsNotTheReport() =
        ask("Otto, don't email Sam the invoice, email Lee the invoice instead", first = sam)
    @Test fun aDifferentRecipientIsNotAStop() = ask("Otto, don't email Alex instead", first = sam)
    @Test fun aNegatedRecipientCannotChangeAnotherJob() = ask("Otto, do not email Alex instead", first = sam)
    @Test fun aShortRefusalIdentifiesOneRecipient() =
        ask("Otto, don't email Sam, use Alex instead", taylor, first = sam, stopFirst = true)
    @Test fun aShortRefusalNamesNeitherOfTwoEmailsToSam() =
        ask("Otto, don't email Sam, use Alex instead", invoice, first = sam)
    @Test fun aNegatedSendCannotChangeTheTimer() = ask("Otto, don't send it to Alex instead", first = timer)
    @Test fun anExactCorrectionCanIdentifyTheOriginal() =
        ask("Otto, don't email Sam the report, email Lee the report instead", first = sam, stopFirst = true)
    @Test fun aBusyEmailCannotReceiveACancelForATimer() = ask("Otto, cancel the timer", first = sam)
    @Test fun aBusyEmailCannotReceiveACancelForAnotherRecipient() = ask("Otto, cancel the email to Alex", first = sam)
    @Test fun aBusyTimerCanBeCancelledByName() = ask("Otto, cancel the timer", sam, first = timer, stopFirst = true)
    @Test fun noStopNeedsNoReplacement() = ask("Otto, no, stop the timer", first = timer, stopFirst = true)

    private val reminder = "Otto, set a timer to email Sam"
    @Test fun anEmailInATimerCannotBeCancelled() = ask("Otto, cancel that email", first = reminder)
    @Test fun anEmailInATimerCannotBeChanged() = ask("Otto, change that email to Alex", first = reminder)
    @Test fun aReminderCannotStandInForAnEmailToSam() = ask("Otto, stop the email to Sam", first = reminder)
    @Test fun aMessageAboutATimerIsNotATimer() = ask("Otto, stop the timer", first = "Otto, email Alex about the timer")
    @Test fun aReminderDoesNotHideTheEmail() = ask("Otto, cancel that email", reminder, stopFirst = true)
    @Test fun changingTheEmailLeavesTheReminderAlone() =
        ask("Otto, change that email to Alex", reminder, stopFirst = true, first = invoice)
    @Test fun anEmailInATimerIsNotTheSubjectOfAChange() = ask("Otto, actually, send the email tomorrow instead", first = reminder)
    @Test fun aTimerInAnEmailCannotBeAdjusted() = ask("Otto, actually, set the timer for five instead", first = "Otto, email Sam the timer")
    @Test fun aLateMentionIsNotTheRecipient() =
        ask("Otto, stop the email to Sam", first = "Otto, email Alex about Sam")

    @Test fun anEmailReminderIsNotASend() = ask("Otto, cancel that email", first = "Otto, set an email reminder")
    @Test fun sendingTimerDetailsIsNotSettingATimer() =
        ask("Otto, stop the timer", first = "Otto, send the timer details to Alex")
    @Test fun aMarkerDoesNotDiscardTheRecipient() = ask("Otto, actually, stop the email to Sam")
    @Test fun theRecipientCanIdentifyOneEmail() = ask("Otto, stop the email to Alex", invoice, stopFirst = true)
    @Test fun aCheckOfSomethingElseIsNotTheJob() =
        ask("Otto, actually, check the weather instead", first = "Otto, check the email")

    @Test fun anAddressLookupIsNotAnEmail() = ask("Otto, stop the email", first = "Otto, find Sam’s email address")

    @Test fun doNotStopLeavesTheEmailAlone() = ask("Otto, don't stop the email")
    @Test fun doNotCancelLeavesTheTimerAlone() = ask("Otto, do not cancel the timer", timer)
    @Test fun negatingACancelAfterAPauseKeepsBothJobs() = ask("Otto, no wait, don’t cancel the timer", timer)
    @Test fun negatedStopDoesNotNeedASharedWord() = ask("Otto, dont stop it")
    @Test fun changingAnEmailCannotStopTheOnlyTimer() = ask("Otto, change that email to Alex", first = timer)
    @Test fun cancellingAnEmailCannotStopTheOnlyTimer() = ask("Otto, cancel that email", first = timer)
    @Test fun cancellingATimerCannotStopTheOnlyEmail() = ask("Otto, cancel that timer")
    @Test fun dontStopTheTimer() = ask("Otto, don’t stop the timer", first = timer)
    @Test fun changingTheEmailSelectsTheEmail() = ask("Otto, change that email to Lee", timer, stopFirst = true)
    @Test fun cancellingTheEmailSelectsTheEmail() = ask("Otto, cancel that email", timer, stopFirst = true)
    @Test fun aSharedNewRecipientCannotSelectTheTimer() =
        ask("Otto, change that email to Alex", first = "Otto, set a timer for Alex")
    @Test fun aSendCannotSelectATimer() = ask("Otto, actually, send it to Lee instead", first = timer)
    @Test fun aRecipientsAddressCannotSelectTheirTimer() =
        ask("Otto, never mind that, don’t use Sam’s address", first = "Otto, set a timer for Sam")
    @Test fun aNumberCanAdjustASingleTimer() =
        ask("Otto, make it fifteen", first = "Otto, set a timer for ten minutes", stopFirst = true)
    @Test fun aNumberCannotSelectAnEmail() = ask("Otto, make it fifteen")
    @Test fun aDifferentRequestCannotSelectATimer() = ask("Otto, make it an email", first = timer)
    @Test fun aSharedDocumentCannotTurnAnotherActionIntoAStop() = ask("Otto, actually, shred the report instead")
    @Test fun aQuestionAfterIMean() = ask("Otto, I mean what time is it?")
    @Test fun aSharedActionWithoutAChange() = ask("Otto, I mean email Alex about lunch")
    @Test fun aSpokenQuestionWithoutPunctuation() = ask("Otto, no, when is the report due")
    @Test fun aQuestionAboutTheReport() = ask("Otto, no, when is the report due?")
    @Test fun aQuestionAboutTheEmail() = ask("Otto, actually what time was the email sent?")
    @Test fun aBareCancellationNamesNeitherJob() = ask("Otto, scratch that", timer)
    @Test fun insteadAloneDoesNotSelectTheNewestJob() = ask("Otto, actually, send it to Lee instead", timer)
    @Test fun eitherEmailCouldBeTheTarget() = ask("Otto, actually, email Lee instead", invoice)
    @Test fun onlyTheEmailMatches() = ask("Otto, actually, email Lee the report instead", timer, stopFirst = true)

    @Test fun recipientAloneCannotSelectAnEmail() = ask("Otto, actually, set the timer for Alex instead")
    @Test fun aSharedVerbCannotSelectATimer() = ask("Otto, actually, set a reminder for Alex", first = timer)
    @Test fun aSharedVerbCannotSelectATimerInstead() = ask("Otto, actually, set a reminder instead", first = timer)

    private val changeEmail = "Otto, no wait, email Lee instead"
    @Test fun completingDuringSpeechCannotTurnACorrectionIntoANewJob() =
        ask(changeEmail, during = 7_000L until 7_900L)
    @Test fun completingDuringThePauseCannotTurnACorrectionIntoANewJob() =
        ask(changeEmail, during = 7_900L until 8_450L)
    @Test fun completingDuringSpeechCannotTransferTheCorrectionToAnotherEmail() =
        ask(changeEmail, invoice, during = 7_000L until 7_900L)

    @Test fun anAudibleResultDuringSpeechCannotStartAnotherEmail() =
        ask(changeEmail, during = 7_000L until 7_900L, audible = true)
    @Test fun anAudibleResultCannotLeaveAnotherEmailAsTheOnlyMatch() =
        ask(changeEmail, invoice, during = 7_000L until 7_900L, audible = true)

    private fun ask(words: String, second: String? = null, stopFirst: Boolean = false,
                    first: String = email, during: LongRange? = null, audible: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val jobs = listOfNotNull(first, second)
        val call = CallTimeline(CallEngine("unclear")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
            ticks(untilMs = 40_000)
            for (job in jobs) {
                if (job == first && during != null) {
                    val delay = if (during.first == 7_000L) 4_800L else 5_550L
                    backend.works("otto", job, reply = if (audible) "Sent." else "",
                        effectAfterMs = delay, replyAfterMs = 100)
                } else backend.works("otto", job, effectAfterMs = 24_000)
            }
            backend.works("otto", "unexpected replacement", effectAfterMs = 500)
            burooj.says(first, 1_000, 1_800)
            if (second != null) burooj.says(second, 3_500, 4_300)
            burooj.says(words, 7_000, 7_900)
        }.run(untilMs = 40_000)

        if (during != null) {
            val done = call.events.filterIsInstance<CallEvent.Run>().single {
                (it.event as? RunEvent.TurnCompleted)?.turnId == "t_1"
            }
            assertTrue("Completion at ${done.at}, expected $during", done.at in during)
        }
        assertEquals(jobs.filterNot { stopFirst && it == first }.associateWith { 1 }, call.backend.effects)
        assertEquals(if (stopFirst) listOf("unclear-turn-1") else emptyList(), call.backend.stopped.map { it.second })
        assertEquals(jobs, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(jobs, call.backend.received.map { it.text })
        assertTrue(call.backend.cardAnswers.isEmpty())
        if (stopFirst && ("cancel" in words || "stop " in words)) assertTrue(call.speaker.spoken.none { "use my correction" in it.text })
        if (audible) assertTrue(call.speaker.spoken.single { it.text == "Sent." }.at in 7_000L until 7_900L)
        if (!audible && during != null && second == null) assertEquals(1, call.speaker.spoken.count {
            it.text.startsWith("The original run finished. I can't tell which changes took effect.")
        })
        // A silent drop or a HeardYou cue cannot pass.
        if (!stopFirst) assertTrue("No audible clarification for $words", call.events.any {
            it.at in 7_900L until 24_000L && (
                (it is CallEvent.Playback && it.state == PlaybackState.Started) ||
                (it is CallEvent.CueSounding && it.sounding && it.phrase in listOf(Cue.WhoFor.phrase(), Cue.RepeatRequest.phrase()))
            )
        })
    }
}
