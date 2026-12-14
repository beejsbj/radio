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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Supertonic's models (about 400 MB of the 555 MB a Supertonic call needs) download like Kokoro's:
 * from a fixed Hugging Face commit, checked against SHA-256 hashes, with their true size reported to
 * the metered-network prompt (T-212 review, finding 3; UPSTREAM.md, the second change to the copy).
 */
class SupertonicDownloadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val requested = mutableListOf<String>()
    private lateinit var appFiles: File
    private val context: ContextWrapper by lazy {
        val dir: File = appFiles
        object : ContextWrapper(null) { override fun getFilesDir(): File = dir }
    }

    @Before fun setUp() {
        appFiles = tmp.newFolder("files")
        // Whatever is asked for, a small file of the wrong bytes: not any real model.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requested) { requested += request.url.encodedPath }
                return MockResponse.Builder().code(200).body(okio.Buffer().write(ByteArray(1_000) { 8 })).build()
            }
        }
        server.start()
        ModelManager.endpoint = server.url("/").toString()
    }

    @After fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        server.close()
    }

    private val supertonic get() = ModelManager.ttsModels(TtsModel.SUPERTONIC, supertonicLatentBuckets = true)

    @Test fun `all sixteen Supertonic files are pinned to one commit, not main`() {
        val files = ModelManager.ttsModels(TtsModel.SUPERTONIC)
        assertEquals(16, files.size)

        for (file in supertonic) {
            assertNotEquals("${file.filename} follows main", "main", file.revision)
            assertTrue("${file.filename}: ${file.revision} is not a commit", Regex("[0-9a-f]{40}").matches(file.revision))
        }
        assertEquals("one commit for the whole set", 1, supertonic.map { it.revision }.toSet().size)
    }

    @Test fun `every Supertonic file has a SHA-256 to check it against`() {
        for (file in supertonic) {
            assertNotNull("${file.filename} has no hash", file.sha256)
            assertTrue("${file.filename}: ${file.sha256}", Regex("[0-9a-f]{64}").matches(file.sha256!!))
        }
        assertEquals("no two files share a hash", supertonic.size, supertonic.map { it.sha256 }.toSet().size)
    }

    @Test fun `every Supertonic file has its published size, so the prompt isn't left to a 256 KB guess`() {
        for (file in supertonic) {
            assertNotEquals("${file.filename} has no expected size", 256_000L, ModelManager.expectedBytes(file))
        }
        // The four graphs are 396.8 MB between them.
        assertEquals(396_760_680L, listOf("duration_predictor", "text_encoder", "vector_estimator", "vocoder")
            .sumOf { name -> ModelManager.expectedBytes(supertonic.single { it.filename == "$name.tflite" }) })
    }

    @Test fun `the metered-network prompt for a Supertonic call states about 555 MB, not about 159 MB`() {
        val planned = ModelManager.plannedModelBytes(context, ttsModel = TtsModel.SUPERTONIC, enableEnhancer = false)

        assertTrue("planned $planned bytes", planned in 550_000_000L..560_000_000L)
    }

    @Test fun `a Kokoro call plans none of Supertonic's files`() {
        val files = ModelManager.models(ModelPrecision.INT8, ttsModel = TtsModel.KOKORO_SHORT_TURN, enableEnhancer = false)

        assertFalse(files.any { it.repo.contains("Supertonic") })
    }

    @Test fun `a Supertonic file is fetched from the pinned commit`() {
        runCatching { runBlocking { ModelManager.ensureModels(context, ttsModel = TtsModel.SUPERTONIC, enableEnhancer = false) } }

        val pinned = supertonic.first().revision
        assertTrue(synchronized(requested) { requested.any { it.startsWith("/soniqo/Supertonic-3-LiteRT/resolve/$pinned/") } })
        assertFalse(synchronized(requested) { requested.any { "/Supertonic-3-LiteRT/resolve/main/" in it } })
    }

    @Test fun `a Supertonic file that doesn't match its hash fails the download and is deleted`() {
        val failure = assertThrows(IOException::class.java) {
            runBlocking { ModelManager.ensureModels(context, ttsModel = TtsModel.SUPERTONIC, enableEnhancer = false) }
        }

        assertTrue(failure.message, "Checksum mismatch" in failure.message.orEmpty())
        val dir = File(appFiles, ModelManager.modelDirName(ModelPrecision.INT8, SttModel.PARAKEET_EOU, SttBackend.ONNX, TtsModel.SUPERTONIC))
        assertFalse("the bad file is gone, so the next call fetches it again", File(dir, "duration_predictor.tflite").exists())
    }

    // T-244: the hash used to be checked after the file had been renamed into place, so a crash in
    // between left a file that was accepted on its size alone.
    @Test fun `a download that doesn't match its hash never reaches its final name`() {
        val dest = File(tmp.newFolder("dl"), "model.bin")

        val failure = assertThrows(IOException::class.java) {
            ModelManager.downloadFile(server.url("/m").toString(), dest, maxRetries = 1, sha256 = "0".repeat(64)) { _, _ -> }
        }

        assertTrue(failure.message, "Checksum mismatch" in failure.message.orEmpty())
        assertFalse("not even briefly: a crash now would leave it to be trusted", dest.exists())
        assertFalse("the bad bytes are not kept to be resumed", File(dest.parentFile, "model.bin.tmp").exists())
    }

    // The order is the point: checked after the rename, a mismatch is deleted too, so the test above
    // alone can't tell the two apart. What is being checked, when it is, is recorded here.
    @Test fun `the hash is checked on the partial file, before the rename into place`() {
        val dest = File(tmp.newFolder("dl3"), "model.bin")
        val checked = mutableListOf<Pair<String, Boolean>>()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(1_000) { 8 })
            .joinToString("") { "%02x".format(it) }

        ModelManager.downloadFile(
            server.url("/m").toString(), dest, maxRetries = 1, sha256 = hash,
            onVerify = { file -> checked += file.name to dest.exists() },
        ) { _, _ -> }

        assertEquals(listOf("model.bin.tmp" to false), checked)
        assertEquals(1_000L, dest.length())
    }

    @Test fun `a download that matches its hash is moved into place`() {
        val dest = File(tmp.newFolder("dl2"), "model.bin")
        // The server sends 1000 bytes of 8.
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(1_000) { 8 })
            .joinToString("") { "%02x".format(it) }

        ModelManager.downloadFile(server.url("/m").toString(), dest, maxRetries = 1, sha256 = hash) { _, _ -> }

        assertEquals(1_000L, dest.length())
    }

    @Test fun `a file that matches its hash is accepted`() {
        val dir = tmp.newFolder("verify")
        File(dir, "hello.bin").writeText("hello")

        ModelManager.verifyModelChecksums(
            dir, mapOf("hello.bin" to "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
        )

        assertTrue(File(dir, "hello.bin").exists())
    }

    @Test fun `a Supertonic graph below its floor isn't a complete download`() {
        fun graph(name: String, size: Long) = File(tmp.newFolder(), name).also { RandomAccessFile(it, "rw").use { f -> f.setLength(size) } }

        for ((name, floor) in listOf(
            "duration_predictor.tflite" to 3_000_000L, "text_encoder.tflite" to 30_000_000L,
            "vector_estimator.tflite" to 200_000_000L, "vocoder.tflite" to 90_000_000L,
        )) {
            assertFalse("$name at ${floor - 1} bytes", ModelManager.isValidModel(graph(name, floor - 1), name))
            assertTrue("$name at $floor bytes", ModelManager.isValidModel(graph(name, floor), name))
        }
    }
}
