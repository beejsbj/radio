package dev.burooj.cockpitradio.call

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * T-215's quality set (contract/judge/addressing-set.jsonl): synthetic lines, each labelled with the
 * bot the turn should go to (null: it stays with the bot the call is with). This measures the
 * phone's own rules on it, writes the result to `build/reports/addressing-rules.json`, and fails if
 * the rules ever get worse than when they were last measured.
 */
class AddressingQualityTest {
    private data class Example(val id: Int, val set: String, val current: String, val transcript: String, val to: String?)

    private val dir = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "contract/judge") }.first { it.isDirectory }

    private fun field(line: String, name: String): String? {
        val match = Regex("\"$name\": (null|\"((?:[^\"\\\\]|\\\\.)*)\"|\\d+)").find(line) ?: error("no $name in $line")
        val raw = match.groupValues[1]
        return when {
            raw == "null" -> null
            raw.startsWith("\"") -> match.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\")
            else -> raw
        }
    }

    private val roster = Regex("\\{\"id\": \"([^\"]+)\", \"name\": \"([^\"]+)\"\\}")
        .findAll(File(dir, "addressing-roster.json").readText().replace(Regex("\\s+"), " ").replace("{ ", "{").replace(" }", "}"))
        .map { CallBot(it.groupValues[1], it.groupValues[2]) }.toList()

    private val examples = File(dir, "addressing-set.jsonl").readLines().filter { it.isNotBlank() }.map {
        Example(field(it, "id")!!.toInt(), field(it, "set")!!, field(it, "current")!!, field(it, "transcript")!!, field(it, "to"))
    }

    @Test
    fun `the phone's rules route the labelled set at least as well as when last measured`() {
        assertTrue("the set has at least 40 examples", examples.size >= 40)
        assertTrue("the roster was read", roster.size >= 9)
        val wrong = mutableListOf<Int>()
        val micros = mutableListOf<Long>()
        repeat(5) { AddressingRules.addressed("warm up, Rose", "otto", roster) } // JIT, not measured
        for (example in examples) {
            val started = System.nanoTime()
            val said = AddressingRules.addressed(example.transcript, example.current, roster).botId
            micros += (System.nanoTime() - started) / 1_000
            val routed = said?.takeIf { it != example.current }
            if (routed != example.to) wrong += example.id
        }
        val right = examples.size - wrong.size
        val median = micros.sorted()[micros.size / 2]
        val heldOut = examples.filter { it.set == "held-out" }
        val heldOutRight = heldOut.count { it.id !in wrong }
        val report = """{"provider": "phone-rules", "examples": ${examples.size}, "right": $right, """ +
            """"accuracy": ${"%.3f".format(right.toDouble() / examples.size)}, """ +
            """"held_out": ${heldOut.size}, "held_out_right": $heldOutRight, """ +
            """"median_latency_us": $median, "wrong_ids": $wrong}"""
        File("build/reports").apply { mkdirs() }.resolve("addressing-rules.json").writeText(report + "\n")
        println(report)
        assertTrue("the rules got worse: $report", right >= RIGHT_WHEN_LAST_MEASURED)
    }

    private companion object {
        /** 75 of 80, measured 2026-12-13 (docs/proof/T-215/quality/phone-rules.json). Raise it when
         *  the rules improve; never lower it to make a change pass. */
        const val RIGHT_WHEN_LAST_MEASURED = 87
    }
}
