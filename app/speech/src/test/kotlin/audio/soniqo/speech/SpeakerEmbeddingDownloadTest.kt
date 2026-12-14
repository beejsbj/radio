package audio.soniqo.speech

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * The speaker-embedding model the own-voice gate uses (T-216; UPSTREAM.md, the third change to the
 * copy): ReDimNet2-B6, about 51 MB, fetched from a fixed commit and checked against its published
 * SHA-256 like Supertonic's files, so a re-export or a tampered file never reaches the gate.
 */
class SpeakerEmbeddingDownloadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var appFiles: File
    private val context: ContextWrapper by lazy {
        val dir: File = appFiles
        object : ContextWrapper(null) { override fun getFilesDir(): File = dir }
    }

    @Before fun setUp() {
        appFiles = tmp.newFolder("files")
        // Whatever is asked for, a small file of the wrong bytes: not the real model.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse.Builder().code(200).body(okio.Buffer().write(ByteArray(2_000) { 8 })).build()
        }
        server.start()
        ModelManager.endpoint = server.url("/").toString()
    }

    @After fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        server.close()
    }

    @Test fun `both files are pinned to one commit and carry their published SHA-256`() {
        val files = ModelManager.speakerEmbeddingModels()

        assertEquals(
            mapOf(
                // Hugging Face's LFS hash for the graph; the licence's hash computed from the file at the commit.
                "ReDimNet2B6.onnx" to "d960e9f713eaba712f44498e82221b6fc12fcd7eaacd367c9eac45d3a6ce59ec",
                "LICENSE" to "3d5a4bf9936a7d09dd770588c0d7cb116fc16916a0310d71fb1fff5d64562101",
            ),
            files.associate { it.filename to it.sha256 },
        )
        assertEquals(setOf("e911e3f063899805f3d94ee5d1db53fff8e9f3e8"), files.map { it.revision }.toSet())
    }

    @Test fun `a graph that doesn't match its hash fails the download and is deleted`() {
        val failure = assertThrows(IOException::class.java) {
            runBlocking { ModelManager.ensureSpeakerEmbeddingModels(context) }
        }

        assertTrue(failure.message, "Checksum mismatch" in failure.message.orEmpty())
        assertFalse("the bad file is gone, so the next attempt fetches it again",
            File(ModelManager.speakerEmbeddingModelDir(context), "ReDimNet2B6.onnx").exists())
        assertFalse(ModelManager.areSpeakerEmbeddingModelsReady(context))
    }
}
