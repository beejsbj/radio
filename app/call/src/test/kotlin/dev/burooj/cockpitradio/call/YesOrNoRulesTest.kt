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
        val lines = arrayOf("yes", "Yes.", "yeah", "yep", "sure", "okay", "OK, go ahead", "yes please", "um, yes", "do it", "yeah, do it", "okay go ahead", "yes, thanks")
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
            "yes but first tell me what the list has on it", "yeah no", "yes but wait",
        )
        assertEquals(lines.associateWith { JudgeAnswer.YesOrNo.Unclear }, judged(*lines))
    }

    @Test
    fun `a yes word inside a dismissal, a condition, a question or anything more is unclear`() {
        // Opus's and Sonnet's reviews of #35, and Codex's: each was a Yes under the old one-sided rule. Speech-to-text
        // drops the question mark, so "are you sure" arrives as plain words. Only a short, closed set is a yes.
        val lines = arrayOf(
            "fine, forget it", "go back", "go away", "sure, after lunch", "I'm okay without it", "ok cool, next one",
            "okay google", "ok google", "I can't approve that", "I didn't say yes", "are you sure", "is that okay",
            "yes please read it again", "fine whatever", "fine", "correct me if I'm wrong", "yes, go ahead Otto",
        )
        assertEquals(lines.associateWith { JudgeAnswer.YesOrNo.Unclear }, judged(*lines))
    }

    @Test
    fun `a clipped question or an acknowledgement is unclear, and thanks after a yes is still a yes`() {
        // Opus, #35 round 3: "you" was a polite word, so "you sure" (a clipped "are you sure") was a yes. And
        // "oh okay" is as often "I see" as "go ahead": a filler before "okay" makes it unclear (provisional, T-218).
        val unclear = arrayOf("you sure", "you okay", "you ok", "oh okay", "hmm okay", "ah okay", "uh okay", "yes you")
        assertEquals(unclear.associateWith { JudgeAnswer.YesOrNo.Unclear }, judged(*unclear))
        val yes = arrayOf("okay", "sure", "okay thanks", "okay thank you", "yes, thank you", "thank you, yes", "um, yes")
        assertEquals(yes.associateWith { JudgeAnswer.YesOrNo.Yes }, judged(*yes))
    }

    @Test
    fun `the call's judge falls back to the rule when it has no chain`() {
        var answer: Result<JudgeAnswer>? = null
        val ask: suspend () -> JudgeAnswer = { FallbackJudge(chain = null).answer(JudgeQuestion.YesOrNo("yes")) }
        ask.startCoroutine(Continuation(EmptyCoroutineContext) { answer = it })
        assertEquals(JudgeAnswer.YesOrNo.Yes, answer?.getOrThrow())
    }
}
