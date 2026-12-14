package dev.burooj.cockpitradio.voice

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A voice the engine can't render must never fail a reply or leave it silent: the speech SDK throws
 * for an unknown or missing voice, so Radio asks for the engine's own default voice instead (the
 * empty id) and says so once (T-212 review, finding 1).
 */
class VoiceChoiceTest {
    @get:Rule val temp = TemporaryFolder()

    private val warnings = mutableListOf<String>()
    private fun choice(vararg available: String) = VoiceChoice(available.toSet(), warnings::add)

    @Test fun `a voice that is on disk is used as asked`() {
        assertEquals("af_bella", choice("af_bella", "am_adam").resolve("af_bella"))
        assertTrue(warnings.isEmpty())
    }

    @Test fun `no voice asked for is the engine's default, with nothing to warn about`() {
        assertEquals("", choice("af_bella").resolve(""))
        assertTrue(warnings.isEmpty())
    }

    @Test fun `a voice the engine doesn't have falls back to the default`() {
        assertEquals("", choice("af_bella").resolve("af_nonexistent"))
    }

    @Test fun `a voice whose file is missing falls back to the default`() {
        // The backend named am_michael, but its 1 KB file never downloaded (offline, an upgrade from T-211).
        assertEquals("", choice("af_heart").resolve("am_michael"))
    }

    @Test fun `a fallback is logged once for each voice, not on every reply`() {
        val c = choice("af_heart")

        repeat(3) { c.resolve("am_michael") }
        c.resolve("bm_george")

        assertEquals(2, warnings.size)
        assertTrue(warnings[0], "am_michael" in warnings[0])
        assertTrue(warnings[1], "bm_george" in warnings[1])
    }

    private fun write(path: String, bytes: Int): File =
        File(temp.root, path).apply { parentFile.mkdirs(); writeBytes(ByteArray(bytes)) }

    @Test fun `Kokoro's voices are the complete 1 KB files in voices, and nothing half-written`() {
        write("voices/af_heart.bin", 1024)
        write("voices/am_adam.bin", 1024)
        write("voices/af_bella.bin", 700) // truncated
        write("voices/af_sky.bin", 0)
        write("voices/bm_george.bin.tmp", 1024) // a download in flight
        write("voices/readme.txt", 1024)

        assertEquals(setOf("af_heart", "am_adam"), VoiceAssets.availableVoices(VoiceEngine.Kokoro, temp.root))
    }

    @Test fun `Supertonic's voices are the non-empty styles in voice_styles`() {
        write("voice_styles/F1.json", 300)
        write("voice_styles/M3.json", 300)
        write("voice_styles/F2.json", 0)
        write("voice_styles/F3.json.tmp", 300)

        assertEquals(setOf("F1", "M3"), VoiceAssets.availableVoices(VoiceEngine.Supertonic, temp.root))
    }

    @Test fun `a model folder with no voices directory has no voices, so every bot falls back`() {
        assertEquals(emptySet<String>(), VoiceAssets.availableVoices(VoiceEngine.Kokoro, temp.root))
        assertEquals(emptySet<String>(), VoiceAssets.availableVoices(VoiceEngine.Supertonic, File(temp.root, "nowhere")))
    }

    // VoiceFront.speak asks for these at the moment a reply is spoken (T-244).
    @Test fun `a reply spoken before the engine's voices are known is spoken in the default voice`() {
        val unknown: VoiceChoice? = null

        assertEquals("", unknown.speakIn("af_bella"))
    }

    @Test fun `a reply is spoken in the voice that is there, and in the default for one that isn't`() {
        val known: VoiceChoice? = choice("af_bella")

        assertEquals("af_bella", known.speakIn("af_bella"))
        assertEquals("", known.speakIn("bm_george"))
        assertEquals("", known.speakIn(""))
    }
}
