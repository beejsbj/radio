package dev.burooj.cockpitradio.wake

import dev.burooj.cockpitradio.call.WakePhrase
import dev.burooj.cockpitradio.call.WakeRouting
import dev.burooj.cockpitradio.call.WakeTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * T-220: the wake phrases in the keyword bundle. `wake-phrases.json` is the data `build_bundle.py` turns
 * into the bundle's `keywords.json`; these tests read it as the repository holds it, and read a
 * `keywords.json` in the layout the builder writes (from the real build, trimmed).
 */
class WakeBundleTest {
    private val keywords = """
        [
          {"kind": "command", "phrase": "send now", "pieces": ["S"], "tokens": [31, 302, 195]},
          {"kind": "wake", "phrase": "hey radio", "bot": "hermes", "name": "Hermes", "pieces": ["HE"], "tokens": [49, 17, 215, 293, 22]},
          {"kind": "wake", "phrase": "hey otto", "bot": "otto", "name": "Otto", "pieces": ["HE"], "tokens": [49, 17, 132, 4, 4, 22]},
          {"kind": "wake", "phrase": "hey burooj inc", "bot": "burooj-inc", "name": "Burooj Inc", "pieces": ["HE"], "tokens": [49, 17, 355, 89]}
        ]
    """.trimIndent()

    @Test
    fun `the wake spotter takes the wake entries and leaves the call's command phrases`() {
        val entries = WakeBundle.parse(keywords)

        assertEquals(listOf("hey radio", "hey otto", "hey burooj inc"), entries.map { it.phrase.phrase })
        assertEquals(WakePhrase("hey burooj inc", "burooj-inc", "Burooj Inc"), entries.last().phrase)
        assertEquals(listOf(49, 17, 132, 4, 4, 22), entries[1].tokens.toList())
    }

    @Test
    fun `a bundle built before the wake phrases holds none`() {
        val old = """[{"phrase": "send now", "pieces": ["S"], "tokens": [31, 302, 195]}]"""
        assertEquals(emptyList<WakeBundle.Entry>(), WakeBundle.parse(old))
    }

    // The data file, as the repository has it: app/app's tests run from app/app.
    private val data = Json.parseToJsonElement(File("../models/kws/wake-phrases.json").readText()).jsonObject["bots"]!!.jsonArray
        .map { it.jsonObject }

    private fun phrasesOf(bot: kotlinx.serialization.json.JsonObject): List<String> =
        bot["phrases"]?.jsonArray?.map { it.jsonPrimitive.content } ?: listOf("hey " + bot["name"]!!.jsonPrimitive.content.lowercase())

    private val table = data.flatMap { bot ->
        phrasesOf(bot).map { WakePhrase(it, bot["id"]!!.jsonPrimitive.content, bot["name"]!!.jsonPrimitive.content) }
    }

    @Test
    fun `Radio, Cockpit, CPR and Hermes all reach Hermes`() {
        for (phrase in WakeRouting.HERMES_PHRASES) {
            assertEquals(phrase, WakeTarget("hermes", "Hermes"), WakeRouting.target(phrase, table))
        }
    }

    @Test
    fun `every bot of the spec answers to hey and its name`() {
        val spec = mapOf(
            "otto" to "otto", "rose" to "rose", "klaw" to "klaw", "cook" to "cook", "coach" to "coach",
            "accountant" to "accountant", "librarian" to "librarian", "scholar" to "scholar", "burooj-inc" to "burooj inc",
        )
        for ((id, spoken) in spec) {
            assertEquals("hey $spoken", id, WakeRouting.target("hey $spoken", table)?.botId)
        }
    }

    @Test
    fun `no phrase is listed twice, and each is hey and a name`() {
        assertEquals(table.size, table.map { it.phrase }.toSet().size)
        assertTrue(table.all { it.phrase.startsWith("hey ") })
    }

    // PR #37 round 2: a bundle that is damaged, half-copied or from another build must not crash Radio at
    // every start. Wake phrases are off, and everything else carries on.
    @Test
    fun `a corrupt keyword bundle loads as no wake phrases instead of throwing`() {
        val dir = java.nio.file.Files.createTempDirectory("files").toFile()
        try {
            val kws = File(dir, dev.burooj.cockpitradio.voice.CommandSpotter.DIR).apply { mkdirs() }
            File(kws, "keywords.json").writeText("[{\"kind\": \"wake\", \"phrase\"")
            File(kws, "config.json").writeText("{}")

            assertEquals(null, WakeSpotter.load(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a wake entry missing its bot loads as no wake phrases instead of throwing`() {
        val dir = java.nio.file.Files.createTempDirectory("files").toFile()
        try {
            val kws = File(dir, dev.burooj.cockpitradio.voice.CommandSpotter.DIR).apply { mkdirs() }
            File(kws, "keywords.json").writeText("""[{"kind": "wake", "phrase": "hey otto", "tokens": [1, 2]}]""")
            File(kws, "config.json").writeText("{}")

            assertEquals(null, WakeSpotter.load(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a spotter that finishes loading after the service stopped is closed, not kept`() {
        val slot = SpotterSlot<Closing>()
        slot.close()
        val late = Closing()

        val kept = slot.offer(late)

        assertFalse(kept)
        assertTrue("the late spotter was closed", late.closed)
        assertEquals(null, slot.current)
    }

    @Test
    fun `a spotter that finishes loading while the service runs is kept, and closed with it`() {
        val slot = SpotterSlot<Closing>()
        val spotter = Closing()

        assertTrue(slot.offer(spotter))
        assertEquals(spotter, slot.current)
        assertFalse(spotter.closed)

        slot.close()

        assertTrue(spotter.closed)
        assertEquals(null, slot.current)
    }

    private class Closing : AutoCloseable {
        var closed = false
        override fun close() { closed = true }
    }
}
