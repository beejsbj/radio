package dev.burooj.cockpitradio.backend

import org.junit.Assert.assertEquals
import org.junit.Test

/** The bot list's `voice` field as the app reads it: every shape the plugin or an older plugin may send (T-212). */
class ContractCodecVoiceTest {
    private fun voiceOf(voiceField: String?): Map<String, String> {
        val field = voiceField?.let { ""","voice":$it""" }.orEmpty()
        return ContractCodec.decodeBots("""{"contract":"v0","bots":[{"id":"otto","name":"Otto"$field}]}""").single().voice
    }

    @Test fun `a voice per engine is read as it was sent`() {
        assertEquals(mapOf("kokoro" to "af_bella", "supertonic" to "F3"), voiceOf("""{"kokoro":"af_bella","supertonic":"F3"}"""))
    }

    @Test fun `a bot list from before voices existed has no voice for any bot`() {
        assertEquals(emptyMap<String, String>(), voiceOf(null))
    }

    @Test fun `a voice that is null is no voice`() {
        assertEquals(emptyMap<String, String>(), voiceOf("null"))
    }

    @Test fun `an engine whose voice is null or not a string is left out, the others kept`() {
        assertEquals(
            mapOf("supertonic" to "F3"),
            voiceOf("""{"kokoro":null,"festival":{"id":"slt"},"supertonic":"F3"}"""),
        )
    }

    @Test fun `an engine the app doesn't know is carried through, to be ignored by the engine lookup`() {
        assertEquals(mapOf("festival" to "slt"), voiceOf("""{"festival":"slt"}"""))
    }

    @Test fun `a voice that is not an object is no voice`() {
        assertEquals(emptyMap<String, String>(), voiceOf(""""af_bella""""))
        assertEquals(emptyMap<String, String>(), voiceOf("[]"))
    }
}
