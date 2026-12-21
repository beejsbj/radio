package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bot currently addressed and the bot whose card was heard can differ. */
class OtherBotApprovalTest {
    @Test fun yesAfterCancellingOttoApprovesOnlyRose() = answer("yes")
    @Test fun noAfterCancellingOttoDeniesOnlyRose() = answer("no")
    @Test fun aLockedStartStillForbidsApproval() = answer("yes", locked = true)

    @Test fun namingOttoCannotReleaseACancelledApproval() = cancelled("Otto, yes")
    @Test fun theNameCanFollowTheLateAnswer() = cancelled("Yes, Otto")
    @Test fun aNamedDenialCannotStartWork() = cancelled("Otto, no")
    @Test fun aNamedGoAheadCannotStartWork() = cancelled("Hey Otto, go ahead")
    @Test fun aNamedOkayCannotStartWork() = cancelled("Otto, okay")
    @Test fun aQuestionAboutYesCannotStartWork() = cancelled("Otto, yes?")
    @Test fun theStaleAnswerCannotComeBackAfterRestart() = cancelled("Otto, yes", restart = true)
    @Test fun aLockedStartCannotTurnTheLateYesIntoWork() = cancelled("Otto, yes", locked = true)
    @Test fun anotherRequestCanStartWithYes() = cancelled("Otto, yes, what time is it?", fresh = true)

    @Test fun emphasisAfterYesIsStillALateAnswer() = cancelled("Otto, yes absolutely")
    @Test fun emphasisBeforeYesIsStillALateAnswer() = cancelled("Otto, definitely yes")
    @Test fun aLongYesIsStillALateAnswer() = cancelled("Otto, yes, I really would like you to do that")
    @Test fun aQualifiedYesCannotBecomeWorkWhenLocked() = cancelled("Yes absolutely, Otto", locked = true)
    @Test fun aQualifiedNoCannotBecomeWorkOnRestart() = cancelled("Otto, no absolutely not", restart = true)
    @Test fun aLongGoAheadCannotBecomeWork() = cancelled("Otto, go ahead with that please")
    @Test fun anEmphaticReplyCannotBecomeWork() = cancelled("Otto, absolutely")
    @Test fun emphaticApprovalAfterAFillerIsStillAnAnswer() = cancelled("Hey Otto, um yes of course")
    @Test fun anUnplacedQuestionCannotBypassAddressing() {
        val bot = CallBot("otto", "Otto")
        val words = "Otto yes what time is it"
        assertEquals(null, AddressingRules.addressed(words, bot.id, listOf(bot)).botId)
        assertTrue(!CorrectionRules.answerAfterCorrection(words, bot))
        cancelled(words)
    }
    @Test fun aFreshAddressedQuestionNeedsNoPunctuation() = cancelled("Hey Otto yes what time is it", fresh = true)
    @Test fun aFreshQuestionCanMentionYes() = cancelled("Otto, what does yes mean?", fresh = true)
    @Test fun aDifferentRequestStillGoesThrough() = cancelled("Otto, explain the train route", fresh = true)

    @Test fun explicitStopCanStillBeAnOrdinaryCommand() = cancelled("Otto, stop the timer", fresh = true)
    @Test fun aPrefixCanNeverApprove() {
        for (text in listOf("yes absolutely", "absolutely", "go ahead with that please", "no absolutely not")) {
            assertEquals(text, JudgeAnswer.YesOrNo.Unclear, YesOrNoRules.judge(text))
        }
    }

    @Test fun aConditionOnYesCannotStartWork() = cancelled("Otto, yes when you're ready")
    @Test fun whyNotIsNotAFreshQuestion() = cancelled("Otto, yes, why not?")
    @Test fun whenConvenientIsNotAFreshQuestion() = cancelled("Yes, when convenient, Otto", restart = true)
    @Test fun anOpenEndedAssentIsNotAJob() = cancelled("Otto, yes whatever works for you")
    @Test fun yesWhereWeAgreedCannotStartWork() = cancelled("Otto, yes, where we agreed")
    @Test fun aConditionalApprovalCannotBecomeWorkOnALockedStart() = cancelled("Otto, yes when you’re ready", locked = true)
    @Test fun evenAFamiliarQuestionWithAnAddedActionStaysLocal() =
        cancelled("Otto, yes, what time is it, go ahead")
    @Test fun aRhetoricalQuestionCannotTurnYesIntoANewJob() = cancelled("Otto, yes, what are you waiting for?")
    @Test fun aTimeQuestionWithoutAnAnswerCanUseDifferentWords() =
        cancelled("Otto, when does the train leave?", fresh = true)
    @Test fun aSelfContainedQuestionAfterYesCanAskForTheDate() = cancelled("Otto, yes, what's the date?", fresh = true)

    @Test fun aRepeatedNameCannotConcealAnAnswer() = cancelled("Otto, Otto, yes when you're ready")
    @Test fun aRepeatedNameKeepsTheActualQuestionIntact() = cancelled("Otto, yes what time is it, Otto?", fresh = true)

    private fun cancelled(words: String, restart: Boolean = false, locked: Boolean = false, fresh: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val original = "Otto, email Sam the report"
        val call = CallTimeline(CallEngine("cancel")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = locked, protectDirect = true) }
            ticks(untilMs = 38_000)
            backend.works("otto", "email", asks = "email Sam the report")
            backend.works("otto", "second", effectAfterMs = 500)
            burooj.says(original, 1_000, 1_800)
            burooj.says("Otto, cancel the email", 11_000, 11_800)
            if (restart) at(20_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            burooj.says(words, 24_000, 24_800)
        }.run(untilMs = 38_000)
        val read = call.speaker.spoken.single { "email Sam the report" in it.text }
        assertTrue(read.at < 11_000)
        assertEquals(listOf("cancel-turn-1"), call.backend.stopped.map { it.second })
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(if (fresh) mapOf("second" to 1) else emptyMap(), call.backend.effects)
        val expected = if (fresh) listOf(original, words) else listOf(original)
        assertEquals(expected, call.backend.received.map { it.text })
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
    }

    private fun answer(words: String, locked: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val rose = CallBot("rose", "Rose")
        val email = "Otto, email Sam the report"
        val timer = "Rose, set a timer"
        val call = CallTimeline(CallEngine("other")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto, rose), ownVoice = true, startedLocked = locked) }
            ticks(untilMs = 36_000)
            backend.works("otto", "email", effectAfterMs = 25_000)
            backend.works("rose", "timer", asks = "set a timer")
            burooj.says(email, 1_000, 1_800)
            burooj.says(timer, 3_000, 3_800)
            burooj.says("Otto, scratch that", 11_000, 11_800)
            burooj.says(words, 23_000, 23_800)
            // A late card from Otto's cancelled run cannot take another yes.
            at(28_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send the email", turnId = "t_1")) }
            burooj.says("yes", 32_000, 32_800)
        }.run(untilMs = 22_000)

        val reading = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { "Rose wants to set a timer" in it.text }
        val heard = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == reading.utteranceId && it.at < 11_000 }
        assertEquals(listOf(PlaybackState.Started, PlaybackState.Finished), heard.map { it.state })
        assertEquals(listOf(rose, otto), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
        assertEquals(listOf(CallAction.StopBotTurn(otto, "t_1")), call.actions.mapNotNull { it.value as? CallAction.StopBotTurn })
        assertTrue(call.backend.cardAnswers.isEmpty())

        call.run(untilMs = 27_000)
        val expected = if (locked) emptyList() else listOf(CallAction.AnswerApproval("rose", "a_t_2", words == "yes"))
        assertEquals(expected, call.backend.cardAnswers)
        call.run(untilMs = 36_000)
        assertEquals(expected, call.backend.cardAnswers)
        val answers = call.events.filterIsInstance<CallEvent.SpeechSegment>().filter { it.at >= 23_000 }
        assertEquals(listOf(words, "yes"), answers.map { it.transcript })
        assertTrue(call.speaker.spoken.none { "send the email" in it.text })
        assertEquals(listOf("otto" to email, "rose" to timer), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf("other-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(if (!locked && words == "yes") mapOf("timer" to 1) else emptyMap(), call.backend.effects)
    }
}
