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
            "quickly add milk", "the short story is on my desk",
        )
        assertEquals(lines.associateWith { JudgeAnswer.ReplyLength.Usual }, judged(*lines))
    }

    /**
     * #44 round 2: every phrasing the Opus and Sonnet reviews raised, with what it gives. A refusal cancels only the ask
     * it governs, reported speech only an ask inside someone else's clause, and the last ask wins. The "pinned" rows
     * are data, not choices: they show what the rules give today ("detailed" is a bare keyword).
     */
    @Test
    fun `the reviews' phrasings, as a table`() {
        val long = JudgeAnswer.ReplyLength.Long
        val short = JudgeAnswer.ReplyLength.Short
        val usual = JudgeAnswer.ReplyLength.Usual
        val table = linkedMapOf(
            // A refusal that is its own clause doesn't touch the ask after it.
            "I don't understand, can you explain it" to long,
            "I don't get it, explain" to long,
            "No, walk me through it again" to long,
            "Not quite, tell me more" to long,
            "don't worry, explain it" to long,
            "never mind, explain it" to long,
            "I'm not sure, can you explain" to long,
            "No, explain it to me fully" to long,
            // ...nor does one with words of its own between, even with no comma (a recogniser may leave it out).
            "I don't get it explain it again" to long,
            "I'm not sure can you explain" to long,
            // A refusal that governs the ask turns it down.
            "don't explain" to usual,
            "no need to go into detail" to usual,
            "not in detail" to usual,
            "don't bother to explain" to usual,
            "without the full story" to usual,
            "walk me through it, not in detail" to usual,
            // Reported speech cancels only an ask inside someone else's clause.
            "Sam asked me to explain it" to usual,
            "my boss said, explain the reasoning" to usual,
            "The log says the backup failed, explain why" to long,
            "I told Sam I'm busy, now explain how the backup works" to long,
            "My boss wants a report. Walk me through how to write it" to long,
            "I asked you yesterday, explain it again" to long,
            "I asked you to explain it" to long,
            // The last ask wins.
            "tell me the long version, no wait, the short version" to short,
            "explain it but keep it short" to short,
            "explain it briefly" to short,
            // More ways to ask for depth.
            "more detail" to long,
            "go into more detail" to long,
            "give me more details" to long,
            "expand on that" to long,
            "tell me everything" to long,
            "say more" to long,
            // The word is a task's content, or put off, not an ask.
            "remind me to explain the backup to Sam tomorrow" to usual,
            "add a note: explain the reasoning to Sam" to usual,
            "tell me more later" to usual,
            // Pinned data: what the rules give today, not a choice.
            "what's the detailed forecast" to long,
            "how detailed is the report" to long,
            "write a detailed report" to long,
            "write a detailed report and email it to me" to long,
            "do the migration step by step" to long,
            "fix the typo in one sentence of the readme" to short,
        )
        assertEquals(table, LinkedHashMap(table.keys.associateWith { ReplyLengthRules.judge(it) }))
    }
}
