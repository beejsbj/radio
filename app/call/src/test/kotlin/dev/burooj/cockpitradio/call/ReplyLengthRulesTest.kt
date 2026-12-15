package dev.burooj.cockpitradio.call

import dev.burooj.cockpitradio.call.JudgeAnswer.ReplyLength
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * T-311: the phone's rule for how long a turn's reply should be. Only an explicit ask changes the usual short style.
 *
 * One test per phrasing, named for it, so a red run says which phrasing broke (#44 round 3). The groups follow the
 * rules in [ReplyLengthRules]. The "pinned" rows are data, not choices: they show what the rules give today.
 */
@RunWith(Parameterized::class)
class ReplyLengthRulesTest(private val said: String, private val expected: ReplyLength) {
    @Test
    fun `gives the length he asked for`() = assertEquals(said, expected, ReplyLengthRules.judge(said))

    companion object {
        private val long = ReplyLength.Long
        private val short = ReplyLength.Short
        private val usual = ReplyLength.Usual

        @JvmStatic
        @Parameterized.Parameters(name = "\"{0}\" is {1}")
        fun phrasings(): List<Array<Any>> = listOf(
            // An explicit ask for depth.
            "explain how the kettle works" to long,
            "can you walk me through it" to long,
            "tell me more about that" to long,
            "go through it step by step" to long,
            "explain your reasoning" to long,
            "give me the long version" to long,
            "I want the full explanation" to long,
            "go deeper on the second part" to long,
            "break it down for me" to long,
            "in detail please" to long,
            "more detail" to long,
            "go into more detail" to long,
            "give me more details" to long,
            "expand on that" to long,
            "tell me everything" to long,
            "say more" to long,
            "can you go over it in more depth" to long,
            "go into more depth" to long,
            "give me the long answer" to long,
            // An explicit ask for brevity.
            "give me the short version" to short,
            "just the short version" to short,
            "briefly, what happened" to short,
            "in one sentence" to short,
            "tldr" to short,
            "keep it short" to short,
            "just the answer" to short,
            "what's the gist" to short,
            // Anything else.
            "" to usual,
            "what time is it" to usual,
            "add milk to my list" to usual,
            "what's the weather tomorrow" to usual,
            "quickly add milk" to usual,
            "the short story is on my desk" to usual,
            // Brevity and depth in one turn: a short explanation (round 3, B1).
            "briefly explain how the backup works" to short,
            "briefly, explain how the backup works" to short,
            "in one sentence, explain the plan" to short,
            "in one sentence, explain how it works" to short,
            "keep it short and explain why it failed" to short,
            "in short, explain why" to short,
            "quickly explain how the backup works" to short,
            "explain it in one or two sentences" to short,
            "explain it in two sentences" to short,
            "give me a sentence or two on it" to short,
            "explain it briefly" to short,
            "explain it but keep it short" to short,
            "explain it in detail but briefly" to short,
            "explain it in detail and briefly" to short,
            // ...unless the brevity is for one part and a way of asking for depth for another (round 4). Not when the
            // brevity has no words of its own in its part (it limits the whole turn), or the depth is only the verb.
            "explain the first part briefly and then the second part in detail" to long,
            "explain the plan in detail and briefly mention the risks" to long,
            "explain part one briefly, then part two in depth" to long,
            "explain part one briefly then part two in depth" to long,
            "explain the plan in detail and give me the risks in one sentence" to long,
            "briefly, explain the plan in detail" to short,
            "explain the backup and restore briefly" to short,
            "keep it short, and explain the second part in detail" to short,
            // ...unless he corrects himself between them: then the later ask wins.
            "tell me the long version, no wait, the short version" to short,
            "the short version, no wait, explain it fully" to long,
            "briefly, actually, walk me through it" to long,
            "keep it short, I mean, explain it properly" to long,
            "in one sentence, sorry, explain it in detail" to long,
            "the gist, scratch that, the long version" to long,
            // A refusal that is its own clause doesn't touch the ask after it.
            "I don't understand, can you explain it" to long,
            "I don't get it, explain" to long,
            "No, walk me through it again" to long,
            "Not quite, tell me more" to long,
            "don't worry, explain it" to long,
            "never mind, explain it" to long,
            "actually never mind, explain it fully" to long,
            "I'm not sure, can you explain" to long,
            "No, explain it to me fully" to long,
            // ...nor does one with words of its own between, nor a bare "no" before the verb, even with no comma (a
            // recogniser may leave it out).
            "I don't get it explain it again" to long,
            "I'm not sure can you explain" to long,
            "no explain it again" to long,
            // A refusal that governs the ask turns it down.
            "don't explain" to usual,
            "don't explain, just do it" to usual,
            "no need to explain" to usual,
            "no need to go into detail" to usual,
            "not in detail" to usual,
            "don't bother to explain" to usual,
            "walk me through it, not in detail" to usual,
            "explain it, but not in detail" to usual,
            "I don't want you to explain it" to usual,
            // ...and every later ask in its clause, whatever words lie between, up to "but", "just" or a correction
            // (round 4). A phrase uses up its words: a refused "in one sentence" is not read again as "one sentence".
            "don't explain it in detail" to usual,
            "no need to explain it in detail" to usual,
            "don't walk me through it step by step" to usual,
            "don't be so detailed" to usual,
            "you don't need to explain it in detail" to usual,
            "I don't need you to explain it step by step" to usual,
            "don't explain how the backup works in detail" to usual,
            "dont explain it in detail" to usual,
            "explain it properly, not in one sentence" to long,
            "walk me through it not in one sentence" to long,
            "not the short version but the long version" to long,
            "don't explain it in detail just give me the gist" to short,
            "don't explain it actually explain it in detail" to long,
            "don't give me any more detail" to usual,
            // Turning down one length is asking for the other (round 3, B2).
            "I don't want the long version" to short,
            "I don't want the short version" to long,
            "I don't need the long version" to short,
            "I don't want to hear the whole explanation" to short,
            "no need for the full explanation" to short,
            "without the full story" to short,
            "don't give me the long version" to short,
            "don't tell me the long version" to short,
            "spare me the long version" to short,
            "don't give me the short version" to long,
            "skip the long version" to short,
            "never give me the long version" to short,
            "stop with the long version" to short,
            "don't read me the whole explanation" to short,
            "don't give us the long version" to short,
            // A refused ask never cancels the other kind he kept (round 3, B2).
            "I want the long version, not the short version" to long,
            "I said explain it in detail, not just the gist" to long,
            "I don't want the short version, explain it properly" to long,
            "keep it short, no need to go into detail" to short,
            // Reported speech cancels only an ask inside someone else's clause, close after the reporting verb.
            "my boss said explain the reasoning" to usual,
            "she asked me to walk her through it" to usual,
            "he wants the long version" to usual,
            "Sam asked me to explain it" to usual,
            "my boss said, explain the reasoning" to usual,
            "The log says the backup failed, explain why" to long,
            "the log says the backup failed explain why" to long,
            "your note says the backup failed, explain why" to long,
            "you said you'd explain it" to long,
            "you said you would explain it" to long,
            "I told Sam I'm busy, now explain how the backup works" to long,
            "My boss wants a report. Walk me through how to write it" to long,
            "I asked you yesterday, explain it again" to long,
            "I asked you to explain it" to long,
            // A task's content, a message to pass on, or put off: not an ask of the bot.
            "remind me to explain the backup to Sam tomorrow" to usual,
            // A phrase uses up its words: "explain" inside "quickly explain" is not read again, past the relay's reach.
            "tell my brother to quickly explain it" to usual,
            "add a note: explain the reasoning to Sam" to usual,
            "tell me more later" to usual,
            "tell me more about it later today" to usual,
            "walk me through it tomorrow" to usual,
            "explain it tonight" to usual,
            "tell Sam to explain it" to usual,
            "remind me, how does the backup work, explain it" to long,
            "remind me how the backup works, explain it" to long,
            // Pinned data: what the rules give today, not a choice.
            "what's the detailed forecast" to long,
            "how detailed is the report" to long,
            "write a detailed report" to long,
            "write a detailed report and email it to me" to long,
            "do the migration step by step" to long,
            "explain the bill to Sam in a text" to long,
            "what does it say about the long version" to long,
            "explain what you'll do tomorrow" to usual,
            "fix the typo in one sentence of the readme" to short,
            // "get" can't join a refusal to its ask, or "I don't get it explain it again" would be turned down.
            "don't get too detailed" to long,
        ).map { (said, length) -> arrayOf(said, length) }
    }
}
