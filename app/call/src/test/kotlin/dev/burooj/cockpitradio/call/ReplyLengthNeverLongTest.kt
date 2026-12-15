package dev.burooj.cockpitradio.call

import dev.burooj.cockpitradio.call.JudgeAnswer.ReplyLength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-311, #44 rounds 6 to 8: Long is earned. Only a listed depth phrase after an asking verb gives it, and never in a
 * turn that turns something down or has a word of brevity, whatever else it says and in whatever order.
 *  - From the rules' own lists (round 6, with round 7's veto words): every depth phrase with every negation and every
 *    word or ask of brevity. This checks the order of the steps.
 *  - From an open vocabulary with no listed depth phrase (round 7): bare verbs, filler, and brevity and refusals in
 *    words the lists don't hold. This checks that nothing else can give Long.
 *  - Every brevity or refusal turn the round-6 re-checks quoted (`reply-length-adversarial.txt`).
 *  - Every listed depth phrase in a status question, in another sense, refused or set aside, or to be sent in text,
 *    with no asking verb before it (round 8). This checks that a depth phrase alone gives nothing.
 */
class ReplyLengthNeverLongTest {
    private fun phrases(list: List<List<String>>) = list.map { it.joinToString(" ") }

    /** Every listed depth phrase, asked for: "explain it in detail", "give me the long version". */
    private val depth = phrases(ReplyLengthRules.DEPTH).map { "explain it $it" } +
        phrases(ReplyLengthRules.LONG_NAMES).map { "give me the $it" }

    private val refusals = ReplyLengthRules.NEGATIONS.toList() +
        listOf("don't", "won't", "can't", "isn't", "shouldn't", "no need", "rather not")

    private val brevity = phrases(ReplyLengthRules.BRIEF) + phrases(ReplyLengthRules.LIMITS) +
        ReplyLengthRules.KEPT.flatMap { listOf("keep it $it", "make it $it", "be $it") } +
        ReplyLengthRules.VETO + ReplyLengthRules.VETO_STEMS + "just the"

    /** Words and phrases with no listed depth phrase in them, nor any two of them side by side. */
    private val open = listOf(
        // Filler.
        "please", "so", "now", "it", "the backup", "can you", "I'm driving", "okay", "for me", "about the outage",
        "the details", "the whole thing", "long", "full",
        // Bare verbs.
        "explain", "walk me through", "tell me about", "go over", "tell me more", "elaborate", "go deeper",
        "break it down", "describe", "talk me through", "expand on",
        // Brevity and refusals in words the lists don't hold.
        "in a nutshell", "real quick", "cliff notes", "headline only", "long story short", "the condensed version",
        "in thirty seconds", "be snappy", "I'd hate that", "go easy", "leave it out", "that was too much", "you ramble",
    )

    /** Every order of [parts]. */
    private fun orders(parts: List<String>): List<List<String>> =
        if (parts.size <= 1) listOf(parts)
        else parts.indices.flatMap { i -> orders(parts.filterIndexed { j, _ -> j != i }).map { listOf(parts[i]) + it } }

    /** Every turn made of [parts], in every order, joined with a space or with a comma. */
    private fun turns(parts: List<String>) = orders(parts).flatMap { listOf(it.joinToString(" "), it.joinToString(", ")) }

    private fun longOnes(turns: Sequence<String>) = turns.filter { ReplyLengthRules.judge(it) == ReplyLength.Long }.toList()

    @Test
    fun `the lists hold depth, refusals and brevity`() {
        // The generator is only as good as its inputs: a list emptied by mistake would make every test below pass.
        assertTrue(depth.size >= 20 && refusals.size >= 40 && brevity.size >= 50 && open.size >= 35)
        // And each depth phrase alone is Long, so the tests below have something to turn down.
        assertEquals(emptyList<String>(), depth.filter { ReplyLengthRules.judge(it) != ReplyLength.Long })
    }

    @Test
    fun `depth with a refusal is never long`() {
        val turns = depth.asSequence().flatMap { d -> refusals.asSequence().flatMap { r -> turns(listOf(d, r)) } }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `depth with brevity is never long`() {
        val turns = depth.asSequence().flatMap { d -> brevity.asSequence().flatMap { b -> turns(listOf(d, b)) } }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `depth with a refusal and brevity, in any order, is never long`() {
        val turns = depth.asSequence().flatMap { d ->
            refusals.asSequence().flatMap { r -> brevity.asSequence().flatMap { b -> turns(listOf(d, b, r)) } }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `nothing without a listed depth phrase is long`() {
        // Every one, two or three of the open vocabulary, repeats allowed, in every order, by a space or a comma.
        val turns = open.asSequence().flatMap { a ->
            sequenceOf(a) + open.asSequence().flatMap { b ->
                turns(listOf(a, b)).asSequence() + open.asSequence().flatMap { c -> listOf("$a $b $c", "$a, $b, $c") }
            }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    /** Turns that hold a depth phrase ({p}) with no asking verb before it in its clause. */
    private val unasked = listOf(
        // Status questions.
        "is it {p}", "is the backup {p} done", "did the sync finish {p}", "was that {p}", "is this the {p}",
        "is my phone {p} charged",
        // Other senses.
        "that was {p}, thanks", "I like the {p}", "open the {p} view", "play {p}", "add {p} to my list",
        "who sings {p}", "what's the {p} forecast", "I {p} agree", "do you know {p}",
        // Refused or set aside, in words no list holds.
        "ditch the {p}, explain it", "the {p} can wait", "I already know the {p}", "{p}? hard pass", "scrap {p}",
        "omit {p} and explain it", "explain it, {p} later maybe",
        // An asking verb only after it.
        "{p} is hard to explain", "the {p} takes ages to go through",
        // To be sent in text.
        "text me {p}", "send me {p}", "email me {p}", "post {p} in the chat", "yes, put {p} in the chat",
    )

    /** A length name ({p}) asked for in text, even after an asking verb. */
    private val inText = listOf(
        "go ahead and text me the {p}", "give me the {p} in a text", "go ahead and post the {p}",
        "take the {p} and email it to me", "go ahead and send me the {p}", "go write up the {p}",
    )

    @Test
    fun `a depth phrase with no asking verb before it is never long`() {
        val all = phrases(ReplyLengthRules.DEPTH) + phrases(ReplyLengthRules.LONG_NAMES)
        val turns = unasked.asSequence().flatMap { frame ->
            all.asSequence().flatMap { p ->
                val turn = frame.replace("{p}", p)
                sequenceOf(turn, "okay so $turn", "$turn please", "hey, $turn, thanks")
            }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `a length name to be sent in text is never long`() {
        val turns = inText.asSequence().flatMap { frame ->
            phrases(ReplyLengthRules.LONG_NAMES).asSequence().map { frame.replace("{p}", it) }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `no brevity or refusal turn the re-checks quoted is long`() {
        val quoted = javaClass.getResource("/reply-length-adversarial.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(quoted.size >= 90)
        assertEquals(emptyList<String>(), quoted.filter { ReplyLengthRules.judge(it) == ReplyLength.Long })
    }
}
