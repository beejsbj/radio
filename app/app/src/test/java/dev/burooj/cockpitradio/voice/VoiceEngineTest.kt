package dev.burooj.cockpitradio.voice

import audio.soniqo.speech.TtsModel
import dev.burooj.cockpitradio.backend.FakeBackend
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The bot list recorded by the plugin's tests carries each bot's voice; the app picks the engine's. */
class VoiceEngineTest {
    private val bots = FakeBackend.fromFixtures()

    @Test fun `every recorded bot arrives with a voice for each engine`() = runTest {
        val listed = bots.listBots()
        assertEquals(listOf("cook", "hermes", "otto", "rose"), listed.map { it.id })
        for (bot in listed) {
            for (engine in VoiceEngine.entries) {
                assertNotEquals("${bot.id} has no ${engine.id} voice", "", engine.voiceFor(bot))
            }
        }
    }

    @Test fun `Otto and Rose are told apart by ear in both engines`() = runTest {
        val listed = bots.listBots().associateBy { it.id }
        for (engine in VoiceEngine.entries) {
            assertNotEquals(engine.voiceFor(listed.getValue("otto")), engine.voiceFor(listed.getValue("rose")))
        }
    }

    @Test fun `a bot the backend names no voice for is spoken in the engine's default`() = runTest {
        val bare = bots.listBots().first().copy(voice = emptyMap())
        assertEquals("", VoiceEngine.Kokoro.voiceFor(bare))
        assertEquals("", VoiceEngine.Supertonic.voiceFor(bare))
    }

    // The default was chosen on the bake-off's numbers (docs/research/2026-12-13-voice-bakeoff.md).
    // These fail when it changes, so changing it is a decision made with those numbers, not a slip.
    @Test fun `Kokoro is the default engine`() {
        assertEquals(VoiceEngine.Kokoro, VoiceEngine.Default)
    }

    @Test fun `each engine runs the model the bake-off timed`() {
        assertEquals(TtsModel.KOKORO_SHORT_TURN, VoiceEngine.Kokoro.model)
        assertEquals(TtsModel.SUPERTONIC, VoiceEngine.Supertonic.model)
    }

    @Test fun `the engine ids are the ones the plugin delivers voices under`() {
        assertEquals(listOf("kokoro", "supertonic"), VoiceEngine.entries.map { it.id })
    }

    @Test fun `engines are found by the id the backend uses`() {
        assertEquals(VoiceEngine.Kokoro, VoiceEngine.fromId("kokoro"))
        assertEquals(VoiceEngine.Supertonic, VoiceEngine.fromId("supertonic"))
        assertNull(VoiceEngine.fromId("festival"))
        assertNull(VoiceEngine.fromId(null))
    }
}
