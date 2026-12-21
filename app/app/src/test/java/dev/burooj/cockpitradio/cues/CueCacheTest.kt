package dev.burooj.cockpitradio.cues

import dev.burooj.cockpitradio.call.Cue
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** T-219: cues are rendered once, kept as files, and rendered again when the voice changes. */
class CueCacheTest {
    private lateinit var dir: File
    private lateinit var cache: CueCache
    private val rendered = mutableListOf<Pair<String, String>>()

    /** A stand-in for the speech engine: a short tone per phrase, with silence round it. */
    private val engine = CueCache.Renderer { text, voice ->
        rendered += text to voice
        val tone = ShortArray(2_400) { (4_000 * Math.sin(it * 0.1 + text.length)).toInt().toShort() }
        Clip(24_000, ShortArray(1_200) + tone + ShortArray(1_200))
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("cues").toFile()
        cache = CueCache(File(dir, "cues"))
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val bots = listOf(CueCatalog.Named("otto", "Otto"), CueCatalog.Named("rose", "Rose"))

    @Test
    fun `every spoken cue has a clip, and each bot has a switching clip of its own`() {
        val specs = CueCatalog.specs(bots)

        assertEquals(
            setOf("heard-you", "working", "done", "needs-yes-or-no", "switched-to-direct", "no-signal", "who-for", "repeat-request", "switching-otto", "switching-rose"),
            specs.map { it.key }.toSet(),
        )
        assertEquals("Switching to Rose.", specs.single { it.key == "switching-rose" }.text)
        val spoken = Cue.entries - setOf(Cue.Switching, Cue.DeliveryUncertain)
        for (cue in spoken) {
            val spec = specs.single { it.key == CueCatalog.key(cue) }
            assertTrue(cue.name, spec.text.isNotBlank())
            assertEquals(CueCatalog.text(cue), spec.text)
        }
        assertEquals(spoken.size + bots.size, specs.size)
    }

    @Test
    fun `the warning never loads cached speech or asks a voice to render the tones`() = runBlocking {
        val old = listOf(
            CueCatalog.Spec("delivery-uncertain", "Check before repeating."),
            CueCatalog.Spec("delivery-unconfirmed", "Unconfirmed."),
        )
        cache.ensure(old, "kokoro", "", engine)
        assertEquals(old.size, cache.load(old, "kokoro", "").size)
        rendered.clear()
        val key = CueCatalog.key(Cue.DeliveryUncertain)
        val specs = CueCatalog.specs(bots)
        assertEquals("delivery-uncertain-tones", key)
        assertEquals("", CueCatalog.text(Cue.DeliveryUncertain))
        assertTrue(specs.none { it.key == key || it.text.isBlank() })
        cache.ensure(specs, "kokoro", "", engine)
        assertEquals(specs.map { it.key }.toSet(), cache.load(specs, "kokoro", "").keys)
        assertTrue(rendered.none { (text, _) -> text.isBlank() || old.any { it.text == text } })
    }

    @Test
    fun `a first run renders every cue, a second renders nothing`() = runBlocking {
        val specs = CueCatalog.specs(bots)

        val first = cache.ensure(specs, "kokoro", "", engine)
        assertEquals(specs.size, first.rendered.size)
        assertEquals(specs.size, rendered.size)

        val second = cache.ensure(specs, "kokoro", "", engine)
        assertEquals(emptyList<String>(), second.rendered)
        assertEquals(specs.size, second.kept.size)
        assertEquals("nothing was synthesized again", specs.size, rendered.size)
    }

    @Test
    fun `changing the voice renders every cue again and removes the old files`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        cache.ensure(specs, "kokoro", "", engine)
        rendered.clear()

        val after = cache.ensure(specs, "kokoro", "af_bella", engine)

        assertEquals(specs.size, after.rendered.size)
        assertTrue("all rendered in the new voice", rendered.all { it.second == "af_bella" })
        assertEquals("one file per cue, none left from the old voice", specs.size, File(dir, "cues").listFiles()!!.size)
        assertEquals(specs.size, cache.load(specs, "kokoro", "af_bella").size)
        // A cue asked for in a voice it hasn't been rendered in is played from its newest file, so
        // asking for the old voice now gives the new one's clips (finding 1): nothing of the old voice is left.
        val newest = cache.load(specs, "kokoro", "af_bella")
        assertEquals(newest.keys, cache.load(specs, "kokoro", "").keys)
        assertTrue(newest.all { (key, clip) -> cache.load(specs, "kokoro", "")[key]?.samples.contentEquals(clip.samples) })
    }

    @Test
    fun `a new bot renders only its own switching cue`() = runBlocking {
        cache.ensure(CueCatalog.specs(bots), "kokoro", "", engine)
        rendered.clear()

        cache.ensure(CueCatalog.specs(bots + CueCatalog.Named("klaw", "Klaw")), "kokoro", "", engine)

        assertEquals(listOf("Switching to Klaw." to ""), rendered)
    }

    @Test
    fun `a failed render is reported, leaves no file, and the others still render`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        val flaky = CueCache.Renderer { text, voice -> if ("Rose" in text) error("engine stopped") else engine.render(text, voice) }

        val outcome = cache.ensure(specs, "kokoro", "", flaky)

        assertEquals(mapOf("switching-rose" to "engine stopped"), outcome.failed)
        assertEquals(specs.size - 1, outcome.rendered.size)
        assertEquals(false, cache.load(specs, "kokoro", "").containsKey("switching-rose"))
    }

    @Test
    fun `cue files are plain WAV, trimmed of the silence round the speech`() = runBlocking {
        val specs = CueCatalog.specs(emptyList())
        cache.ensure(specs, "kokoro", "", engine)

        val clip = cache.load(specs, "kokoro", "").getValue("done")

        assertEquals(24_000, clip.sampleRate)
        assertTrue("silence trimmed to a short margin: ${clip.samples.size}", clip.samples.size < 2_400 + 2 * 400)
        val bytes = Wav.encode(clip)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals(clip.samples.toList(), Wav.decode(bytes)!!.samples.toList())
    }

    @Test
    fun `resampling keeps the length in time`() {
        val clip = Clip(24_000, ShortArray(2_400) { (it * 10).toShort() })

        val up = clip.resampled(48_000)

        assertEquals(4_800, up.samples.size)
        assertEquals(clip.durationMs, up.durationMs)
    }

    // -- a voice the engine can't speak, and a cache that isn't trusted blindly ------------------

    /** An engine that knows only the default voice and one other, as Kokoro knows its eight. */
    private val picky = CueCache.Renderer { text, voice ->
        if (voice != "" && voice != "af_heart") throw RuntimeException("unknown voice $voice")
        engine.render(text, voice)
    }

    @Test
    fun `a voice the engine does not know falls back to the default and keeps the working cues`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        cache.ensure(specs, "kokoro", "", picky)
        val filesBefore = File(dir, "cues").listFiles()!!.map { it.name }.sorted()

        val resolved = cache.ensureWithFallback(specs, "kokoro", "af_bella", defaultVoice = "", picky)

        assertEquals("fell back to the default voice", "", resolved.voice)
        assertEquals("nothing needed rendering again", emptyList<String>(), resolved.outcome.rendered)
        assertEquals(filesBefore, File(dir, "cues").listFiles()!!.map { it.name }.sorted())
        assertEquals(specs.size, cache.load(specs, "kokoro", resolved.voice).size)
    }

    @Test
    fun `a rejected voice with no cues yet renders the default voice instead`() = runBlocking {
        val specs = CueCatalog.specs(bots)

        val resolved = cache.ensureWithFallback(specs, "kokoro", "af_bella", defaultVoice = "", picky)

        assertEquals("", resolved.voice)
        assertEquals(specs.size, resolved.outcome.rendered.size)
    }

    @Test
    fun `one cue failing for another reason does not change the voice`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        val flaky = CueCache.Renderer { text, voice -> if ("Rose" in text) error("engine stopped") else engine.render(text, voice) }

        val resolved = cache.ensureWithFallback(specs, "kokoro", "af_heart", defaultVoice = "", flaky)

        assertEquals("af_heart", resolved.voice)
        assertEquals(setOf("switching-rose"), resolved.outcome.failed.keys)
    }

    @Test
    fun `a failed render leaves the cues that were working`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        cache.ensure(specs, "kokoro", "", engine)
        val broken = CueCache.Renderer { _, _ -> error("engine stopped") }

        val outcome = cache.ensure(specs, "kokoro", "af_heart", broken)

        assertEquals(specs.size, outcome.failed.size)
        assertEquals("the old voice's cues are still on disk", specs.size, File(dir, "cues").listFiles()!!.size)
    }

    @Test
    fun `until the new voice is rendered, the old voice's cue still plays`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        cache.ensure(specs, "kokoro", "", engine)

        val during = cache.load(specs, "kokoro", "af_heart")

        assertEquals("the cues of the old voice stand in", specs.size, during.size)
    }

    @Test
    fun `a truncated or damaged WAV is not a clip, and is rendered again`() = runBlocking {
        val specs = CueCatalog.specs(emptyList())
        cache.ensure(specs, "kokoro", "", engine)
        val damaged = cache.file(specs.first(), "kokoro", "")
        damaged.writeBytes(Wav.encode(Clip(24_000, ShortArray(100))).copyOf(30))

        assertNull(Wav.decode(damaged.readBytes()))
        // A header that claims a tiny fmt chunk is rejected, not read past its end.
        val tinyFmt = Wav.encode(Clip(24_000, ShortArray(100))).also { it[16] = 4 }
        assertNull(Wav.decode(tinyFmt))

        val outcome = cache.ensure(specs, "kokoro", "", engine)

        assertEquals(listOf(specs.first().key), outcome.rendered)
    }

    // Hydrogen H4 on a0b8a54: "every cue has a file" must mean every cue has a clip, or a damaged file is never re-rendered.
    @Test
    fun `a cache with a damaged file is not complete, and is when every file is a clip`() = runBlocking {
        val specs = CueCatalog.specs(bots)
        assertTrue("nothing rendered yet", !cache.isComplete(specs, "kokoro", ""))
        cache.ensure(specs, "kokoro", "", engine)
        assertTrue(cache.isComplete(specs, "kokoro", ""))

        cache.file(specs.first(), "kokoro", "").writeBytes(ByteArray(10))

        assertTrue("a 10-byte file is not a cue", !cache.isComplete(specs, "kokoro", ""))
    }
}
