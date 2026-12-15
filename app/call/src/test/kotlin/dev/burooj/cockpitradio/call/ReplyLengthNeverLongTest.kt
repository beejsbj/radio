package dev.burooj.cockpitradio.call

import dev.burooj.cockpitradio.call.JudgeAnswer.ReplyLength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-311, #44 round 6: no turn that turns something down or asks for brevity comes out Long, whatever its asks and
 * their order. Generated from the rules' own lists, so a new entry is covered as it is added.
 */
class ReplyLengthNeverLongTest {
    private fun phrases(list: List<List<String>>) = list.map { it.joinToString(" ") }

    private val depth = phrases(ReplyLengthRules.WAYS) + phrases(ReplyLengthRules.VERBS)

    private val refusals = ReplyLengthRules.NEGATIONS.toList() +
        listOf("don't", "won't", "can't", "isn't", "shouldn't", "no need", "rather not")

    private val brevity = phrases(ReplyLengthRules.BRIEF) + phrases(ReplyLengthRules.LIMITS) +
        ReplyLengthRules.KEPT.map { "keep it $it" } +
        ReplyLengthRules.INTENSIFIERS.flatMap { i -> ReplyLengthRules.KEPT.map { "keep it $i $it" } }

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
        assertTrue(depth.size >= 20 && refusals.size >= 15 && brevity.size >= 20)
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
            refusals.asSequence().flatMap { r -> brevity.asSequence().flatMap { b -> turns(listOf(d, r, b)) } }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }
}
