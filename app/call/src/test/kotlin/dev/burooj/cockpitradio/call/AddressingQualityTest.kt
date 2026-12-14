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

    /** How the rules did on [lines]: right, false switches (the rules moved a turn that should stay,
     *  or moved it to the wrong bot) and misses (the turn should move and the rules left it). */
    private data class Score(val total: Int, val right: Int, val falseSwitches: List<Int>, val misses: List<Int>)

    private fun score(lines: List<Example>, routed: Map<Int, String?>): Score {
        val falseSwitches = lines.filter { routed[it.id] != null && routed[it.id] != it.to }.map { it.id }
        val misses = lines.filter { it.to != null && routed[it.id] == null }.map { it.id }
        return Score(lines.size, lines.count { routed[it.id] == it.to }, falseSwitches, misses)
    }

    private fun Score.json() =
        """{"examples": $total, "right": $right, "false_switches": ${falseSwitches.size}, "misses": ${misses.size}, """ +
            """"false_switch_ids": $falseSwitches, "miss_ids": $misses}"""

    @Test
    fun `the phone's rules route the labelled sets at least as well as when last measured`() {
        assertTrue("the set has at least 40 examples", examples.size >= 40)
        assertTrue("the roster was read", roster.size >= 9)
        val routed = mutableMapOf<Int, String?>()
        val micros = mutableListOf<Long>()
        repeat(5) { AddressingRules.addressed("warm up, Rose", "otto", roster) } // JIT, not measured
        for (example in examples) {
            val started = System.nanoTime()
            val said = AddressingRules.addressed(example.transcript, example.current, roster).botId
            micros += (System.nanoTime() - started) / 1_000
            routed[example.id] = said?.takeIf { it != example.current }
        }
        val median = micros.sorted()[micros.size / 2]
        val earlier = score(examples.filter { it.set != "fresh-dev" && it.set != "statements" }, routed)
        val freshDev = score(examples.filter { it.set == "fresh-dev" }, routed)
        val statements = score(examples.filter { it.set == "statements" }, routed)
        val heldOut = examples.filter { it.set == "held-out" }
        val report = """{"provider": "phone-rules", "median_latency_us": $median, """ +
            """"held_out": ${heldOut.size}, "held_out_right": ${heldOut.count { routed[it.id] == it.to }}, """ +
            """"earlier_sets": ${earlier.json()}, "fresh_dev": ${freshDev.json()}, "statements": ${statements.json()}}"""
        File("build/reports").apply { mkdirs() }.resolve("addressing-rules.json").writeText(report + "\n")
        println(report)
        assertTrue("the rules got worse on the earlier sets: $report", earlier.right >= EARLIER_RIGHT)
        assertTrue("the rules switch falsely more often on the earlier sets: $report", earlier.falseSwitches.size <= EARLIER_FALSE_SWITCHES)
        assertTrue("the rules got worse on the fresh-dev lines: $report", freshDev.right >= FRESH_DEV_RIGHT)
        assertTrue("the rules switch falsely more often on the fresh-dev lines: $report", freshDev.falseSwitches.size <= FRESH_DEV_FALSE_SWITCHES)
        assertTrue("the rules got worse on the statement lines: $report", statements.right >= STATEMENTS_RIGHT)
        assertTrue("the rules switch falsely more often on the statement lines: $report", statements.falseSwitches.size <= STATEMENTS_FALSE_SWITCHES)
    }

    private companion object {
        /** Measured 2026-12-13 (docs/proof/T-255/). Raise them when the rules improve; never lower
         *  them to make a change pass. "Earlier" is the 92 lines of T-215 (87 right, 2 false
         *  switches, 3 misses before T-255 too); "fresh-dev" is the 60 written for T-255 by an agent
         *  that had not seen the rules (50 right, 5 false switches, 5 misses before, then fixed
         *  with those lines in view: 60 until round 3, which dropped "the" from the question words, so
         *  "Rose is the dog fed yet" (1006, 1011, 1047) became three safe misses: 57 is the floor, 0 false
         *  switches the ceiling, deliberately); "statements" is the 24
         *  lines T-255 round 2 added, half statements that must stay and half questions that switch
         *  (16 right, 5 false switches, 3 misses under round 1; 19, 0, 5 now). */
        const val EARLIER_RIGHT = 87
        const val EARLIER_FALSE_SWITCHES = 2
        const val FRESH_DEV_RIGHT = 57
        const val FRESH_DEV_FALSE_SWITCHES = 0
        const val STATEMENTS_RIGHT = 19
        const val STATEMENTS_FALSE_SWITCHES = 0
    }
}
