package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-367 item 14: the tick that ends a call by farewell must not also answer a card. */
class FarewellCardTimeoutTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private val approval = RunEvent.ApprovalRequested("otto", "approval", "set a timer")
    private val question = RunEvent.QuestionAsked("otto", "question", "Set a timer?", choices = listOf("Yes", "No"))

    private fun awaitingBothVerdicts(card: RunEvent): CallTimeline {
        val call = CallTimeline(CallEngine("farewell")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 60_000
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) {
                CallEvent.CallStarted(
                    it, otto, CallMode.Direct, CallSettings(handsFree = true, cues = false),
                    roster = listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true,
                )
            }
            at(1_000) { CallEvent.Run(it, card) }
            burooj.says("yes", fromMs = 6_000, toMs = 6_700)
            burooj.says("Otto, goodbye", fromMs = 7_900, toMs = 8_800)
            run(untilMs = 10_000)
        }
        val asked = call.actions.mapNotNull { (it.value as? CallAction.AskJudge)?.question }
        assertEquals(2, asked.size)
        assertEquals(JudgeQuestion.YesOrNo("yes"), asked.first())
        assertEquals("Otto, goodbye", (asked.last() as JudgeQuestion.Addressed).transcript)
        assertTrue(call.backend.cardAnswers.isEmpty())
        return call
    }

    private fun delayedTickEndsWithoutAnswering(card: RunEvent) {
        val call = awaitingBothVerdicts(card)
        // The timeline normally delivers each scheduled tick on time. Here the next tick arrives
        // after both four-second deadlines, while the judge's answers are still outstanding.
        val actions = call.engine.handle(CallEvent.Tick(14_000))
        val end = CallAction.EndCall(EndReason.Bye)
        assertEquals(listOf(end), actions.filterIsInstance<CallAction.EndCall>())
        assertEquals(emptyList<CallAction>(), actions.filter { it is CallAction.AnswerApproval || it is CallAction.AnswerQuestion })
        assertEquals(end, actions.last())
    }

    @Test
    fun `a farewell timeout cannot approve after End`() = delayedTickEndsWithoutAnswering(approval)

    @Test
    fun `a farewell timeout cannot answer a question after End`() = delayedTickEndsWithoutAnswering(question)

    @Test
    fun `a card timeout before the farewell still answers once`() {
        for ((card, answer) in listOf(
            approval to CallAction.AnswerApproval("otto", "approval", approved = true),
            question to CallAction.AnswerQuestion("otto", "question", "Yes"),
        )) {
            val call = awaitingBothVerdicts(card).run(untilMs = 75_000)
            assertEquals(listOf(answer), call.backend.cardAnswers)
            val sent = call.actions.single { it.value == answer }
            val end = call.actions.single { it.value == CallAction.EndCall(EndReason.Bye) }
            assertTrue(sent.at < end.at)
        }
    }
}
