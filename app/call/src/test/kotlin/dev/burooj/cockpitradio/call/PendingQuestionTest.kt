package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An earlier turn is still being placed when a question arrives. All speech is synthetic. */
class PendingQuestionTest {
    private val call = CallEngine("pending")
    private val otto = CallBot("otto", "Otto")
    private val actions = mutableListOf<CallAction>()
    private val words = "the blue parcel is on the counter"

    private fun event(e: CallEvent) = call.handle(e).also { actions += it }

    private fun finish(from: Long, text: String, ready: Long = from + 600) {
        event(CallEvent.SpeechSegment(ready, from, from + 500, text, OwnVoice.Burooj))
        event(CallEvent.TurnModelVerdict(ready, from + 500, true))
    }

    private fun say(at: Long, text: String) {
        event(CallEvent.SpeechStarted(at))
        finish(at, text)
    }

    private fun verdict(at: Long, yes: Boolean, id: String? = null) {
        val question = actions.filterIsInstance<CallAction.AskJudge>().last()
        event(CallEvent.JudgeAnswered(at, question.questionId, JudgeAnswer.Addressed(id, toABot = yes)))
    }

    private fun question(choices: List<String> = emptyList(), locked: Boolean = false, approval: Boolean = false) {
        event(CallEvent.CallStarted(0, otto, CallMode.Direct, CallSettings(handsFree = true, cues = false),
            listOf(otto), ownVoice = true, startedLocked = locked, protectDirect = true))
        say(1000, "Otto, check the parcel list")
        say(2500, "a customer is here")
        assertEquals(1, actions.filterIsInstance<CallAction.AskJudge>().size)
        val card = if (approval) RunEvent.ApprovalRequested("otto", "a", "check the parcel list")
            else RunEvent.QuestionAsked("otto", "q", "Which parcel?", choices)
        val reading = event(CallEvent.Run(3200, card))
            .filterIsInstance<CallAction.Speak>().single()
        event(CallEvent.Playback(3300, reading.utteranceId, PlaybackState.Started))
        event(CallEvent.Playback(4400, reading.utteranceId, PlaybackState.Finished))
    }

    private fun privateWords(text: String) {
        say(8000, "Radio, that felt off")
        event(CallEvent.EndRequested(9500))
        assertEquals(1, actions.filterIsInstance<CallAction.MarkFeltOff>().size)
        assertTrue(actions.none { it is CallAction.AnswerQuestion || it is CallAction.AnswerApproval })
        assertTrue("unexpected question, transcript, turn or mark", actions.none { text in it.toString() })
    }

    @Test fun anApprovalCannotRecordAnUnrelatedRemark() {
        question(approval = true)
        val earlier = actions.filterIsInstance<CallAction.AskJudge>().single()
        say(4800, words)
        event(CallEvent.JudgeAnswered(5800, earlier.questionId, JudgeAnswer.Addressed(null, toABot = false)))
        privateWords(words)
    }

    @Test fun onlyAFreshYesCanApproveAfterTheEarlierLineIsPlaced() {
        question(approval = true)
        event(CallEvent.SpeechStarted(4800))
        verdict(5350, true)
        finish(4800, "yes", ready = 5900)
        assertTrue(actions.none { it is CallAction.AskJudge && it.question is JudgeQuestion.YesOrNo })
        assertTrue(actions.none { it is CallAction.AnswerApproval })
        say(6500, "yes")
        val fresh = actions.filterIsInstance<CallAction.AskJudge>().single { it.question is JudgeQuestion.YesOrNo }
        event(CallEvent.JudgeAnswered(7200, fresh.questionId, JudgeAnswer.YesOrNo.Yes))
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a", true)), actions.filterIsInstance<CallAction.AnswerApproval>())
    }

    @Test fun freeTextCannotOvertakeARejection() {
        question()
        say(4800, words)
        verdict(5800, false)
        privateWords(words)
    }

    @Test fun aChoiceCannotOvertakeARejection() {
        question(listOf("Blue", "Red"))
        say(4800, "Blue")
        verdict(5800, false)
        privateWords("text=Blue")
        assertEquals(1, actions.filterIsInstance<CallAction.AskJudge>().size)
    }

    @Test fun neitherTheVerdictNorClosingTheCardReleasesLateDictation() {
        question()
        event(CallEvent.SpeechStarted(4800))
        event(CallEvent.Run(5350, RunEvent.CardClosed("otto", "q")))
        verdict(5500, true)
        finish(4800, words, ready = 5900)
        privateWords(words)
    }

    @Test fun aFreshAnswerAfterPlacementStillWorksOnce() {
        question()
        event(CallEvent.SpeechStarted(4800))
        verdict(5350, true)
        finish(4800, words, ready = 5900)
        say(6500, "the green parcel")
        assertEquals(listOf(CallAction.AnswerQuestion("otto", "q", "the green parcel")),
            actions.filterIsInstance<CallAction.AnswerQuestion>())
        assertTrue(actions.none { words in it.toString() })
    }

    @Test fun aNamedRequestWaitsItsTurnInsteadOfBecomingAnAnswer() {
        question()
        val request = "Otto, find the green parcel"
        say(4800, request)
        verdict(5800, false)
        verdict(6100, true, otto.id)
        assertTrue(actions.none { it is CallAction.AnswerQuestion })
        assertEquals(listOf("Otto, check the parcel list", request),
            actions.filterIsInstance<CallAction.SendVoiceTurn>().map { it.text })
    }

    @Test fun lockedPhoneCannotTurnAChoiceIntoAJudgeQuestion() {
        question(listOf("Blue", "Red"), locked = true)
        say(4800, "Blue")
        verdict(5800, false)
        assertEquals(1, actions.filterIsInstance<CallAction.AskJudge>().size)
        assertTrue(actions.none { it is CallAction.AnswerQuestion })
    }
}
