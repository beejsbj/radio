package dev.burooj.cockpitradio.call

import dev.burooj.cockpitradio.call.JudgeAnswer.ReplyLength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-311, #44 rounds 6 and 7: Long is earned. Only a listed depth phrase gives it, and never in a turn that turns
 * something down or has a word of brevity, whatever else it says and in whatever order.
 *  - From the rules' own lists (round 6, with round 7's veto words): every depth phrase with every negation and every
 *    word or ask of brevity. This checks the order of the steps.
 *  - From an open vocabulary with no listed depth phrase (round 7): bare verbs, filler, and brevity and refusals in
 *    words the lists don't hold. This checks that nothing else can give Long.
 *  - Every brevity or refusal turn the round-6 re-checks quoted (`reply-length-adversarial.txt`).
 */
class ReplyLengthNeverLongTest {
    private fun phrases(list: List<List<String>>) = list.map { it.joinToString(" ") }

    private val depth = phrases(ReplyLengthRules.DEPTH)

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
        assertTrue(depth.size >= 20 && refusals.size >= 30 && brevity.size >= 50 && open.size >= 35)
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

    @Test
    fun `no brevity or refusal turn the re-checks quoted is long`() {
        val quoted = javaClass.getResource("/reply-length-adversarial.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(quoted.size >= 90)
        assertEquals(emptyList<String>(), quoted.filter { ReplyLengthRules.judge(it) == ReplyLength.Long })
    }
}
