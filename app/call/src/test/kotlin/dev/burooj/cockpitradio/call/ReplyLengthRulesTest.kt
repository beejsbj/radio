package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** T-311: the phone's rule for how long a turn's reply should be. Only an explicit ask changes the usual short style. */
class ReplyLengthRulesTest {
    private fun judged(vararg lines: String) = lines.associateWith { ReplyLengthRules.judge(it) }

    @Test
    fun `an explicit ask for depth is long`() {
        val lines = arrayOf(
            "explain how the kettle works", "can you walk me through it", "tell me more about that",
            "go through it step by step", "explain your reasoning", "give me the long version",
            "I want the full explanation", "go deeper on the second part", "break it down for me", "in detail please",
        )
        assertEquals(lines.associateWith { JudgeAnswer.ReplyLength.Long }, judged(*lines))
    }

    @Test
    fun `an explicit ask for brevity is short`() {
        val lines = arrayOf(
            "give me the short version", "just the short version", "briefly, what happened", "in one sentence",
            "tldr", "keep it short", "just the answer", "what's the gist",
        )
        assertEquals(lines.associateWith { JudgeAnswer.ReplyLength.Short }, judged(*lines))
    }

    @Test
    fun `anything else, a quoted ask, a refused ask or both at once, is the usual style`() {
        val lines = arrayOf(
            "", "what time is it", "add milk to my list", "what's the weather tomorrow",
            "my boss said explain the reasoning", "she asked me to walk her through it", "he wants the long version",
            "don't explain, just do it", "no need to explain", "no need for the full explanation",
            "explain it but keep it short", "quickly add milk", "the short story is on my desk",
        )
        assertEquals(lines.associateWith { JudgeAnswer.ReplyLength.Usual }, judged(*lines))
    }
}
