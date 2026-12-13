package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.backend.Fixtures
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Kokoro's extra English voices: fetched once, 1 KB each, and a bad answer never leaves a bad file. */
class VoiceAssetsTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private lateinit var modelDir: File

    @Before fun setUp() {
        server.start()
        modelDir = temp.newFolder("models")
    }

    @After fun tearDown() = server.close()

    private fun voiceBytes() = Buffer().write(ByteArray(1024) { 7 })
    private fun urlOf(voice: String) = server.url("/voices/$voice.bin").toString()

    private fun ensure(vararg voices: String) =
        VoiceAssets.ensureKokoroVoices(modelDir, voices.toList(), OkHttpClient(), ::urlOf)

    @Test fun `fetches a missing voice into the model folder's voices directory`() {
        server.enqueue(MockResponse.Builder().body(voiceBytes()).build())

        assertEquals(setOf("af_bella"), ensure("af_bella"))

        assertEquals(1024L, File(modelDir, "voices/af_bella.bin").length())
        assertEquals("/voices/af_bella.bin", server.takeRequest().url.encodedPath)
    }

    @Test fun `does not fetch a voice it already has`() {
        File(modelDir, "voices").mkdirs()
        File(modelDir, "voices/am_adam.bin").writeBytes(ByteArray(1024))

        assertEquals(setOf("am_adam"), ensure("am_adam"))

        assertEquals(0, server.requestCount)
    }

    @Test fun `a voice the server refuses is left out and nothing is left behind`() {
        server.enqueue(MockResponse.Builder().code(404).build())

        assertEquals(emptySet<String>(), ensure("bm_george"))

        assertFalse(File(modelDir, "voices/bm_george.bin").exists())
        assertFalse(File(modelDir, "voices/bm_george.bin.tmp").exists())
    }

    @Test fun `a truncated voice is not kept as if it were whole`() {
        server.enqueue(MockResponse.Builder().body(Buffer().write(ByteArray(100))).build())

        assertEquals(emptySet<String>(), ensure("af_sky"))

        assertFalse(File(modelDir, "voices/af_sky.bin").exists())
    }

    @Test fun `one failure does not stop the others`() {
        server.enqueue(MockResponse.Builder().code(500).build())
        server.enqueue(MockResponse.Builder().body(voiceBytes()).build())

        assertEquals(setOf("af_nicole"), ensure("bf_emma", "af_nicole"))
    }

    @Test fun `the voices fetched are the plugin's English catalogue, pinned to the SDK's own revision`() {
        assertEquals(9, VoiceAssets.KOKORO_ENGLISH_VOICES.size)
        assertTrue("af_heart" in VoiceAssets.KOKORO_ENGLISH_VOICES)
        assertTrue(VoiceAssets.kokoroVoiceUrl("af_bella").endsWith("/resolve/${VoiceAssets.KOKORO_REVISION}/voices/af_bella.bin"))
    }

    @Test fun `the Kokoro voices the app downloads are the ones the plugin may deliver`() {
        // contract/fixtures/v0/voice-catalogue.json is recorded by the plugin's tests from voices.py.
        val plugin = Json.parseToJsonElement(Fixtures.read("voice-catalogue.json"))
            .jsonObject.getValue("kokoro").jsonArray.map { it.jsonPrimitive.content }

        assertEquals(plugin.sorted(), VoiceAssets.KOKORO_ENGLISH_VOICES.sorted())
    }
}
