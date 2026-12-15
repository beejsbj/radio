package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** T-218: the phone's own rule for a clear yes or no, used whenever the judge chain doesn't answer (its default). */
class YesOrNoRulesTest {
    private fun judged(vararg lines: String) = lines.associateWith { YesOrNoRules.judge(it) }

    @Test
    fun `a short plain yes is a yes`() {
        val lines = arrayOf("yes", "Yes.", "yeah", "yep", "sure", "okay", "OK, go ahead", "yes please", "um, yes", "do it", "yes, go ahead Otto")
        assertEquals(lines.associateWith { JudgeAnswer.YesOrNo.Yes }, judged(*lines))
    }

    @Test
    fun `a short plain no is a no`() {
        val lines = arrayOf("no", "No.", "nope", "no, don't", "don't do that", "cancel", "not now", "no thanks", "deny")
        assertEquals(lines.associateWith { JudgeAnswer.YesOrNo.No }, judged(*lines))
    }

    @Test
    fun `a mumble, a hedge, a question, both or a long line is unclear`() {
        val lines = arrayOf(
            "", "um", "hmm", "mm", "maybe", "I guess so", "I think so", "probably", "I don't know", "not sure",
            "yes no", "no wait yes", "sure, why not", "what was that", "which one?", "always", "approve always",
            "yes but first tell me what the list has on it",
        )
        assertEquals(lines.associateWith { JudgeAnswer.YesOrNo.Unclear }, judged(*lines))
    }

    @Test
    fun `the call's judge falls back to the rule when it has no chain`() {
        var answer: Result<JudgeAnswer>? = null
        val ask: suspend () -> JudgeAnswer = { FallbackJudge(chain = null).answer(JudgeQuestion.YesOrNo("yes")) }
        ask.startCoroutine(Continuation(EmptyCoroutineContext) { answer = it })
        assertEquals(JudgeAnswer.YesOrNo.Yes, answer?.getOrThrow())
    }
}
