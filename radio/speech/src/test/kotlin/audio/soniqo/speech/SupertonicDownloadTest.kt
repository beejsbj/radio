package audio.soniqo.speech

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Supertonic's models (about 400 MB of the 555 MB a Supertonic call needs) download like Kokoro's:
 * from a fixed Hugging Face commit, checked against SHA-256 hashes, with their true size reported to
 * the metered-network prompt (T-212 review, finding 3; UPSTREAM.md, the second change to the copy).
 */
class SupertonicDownloadTest {
    @TempDir lateinit var tmp: File

    private val server = MockWebServer()
    private val requested = mutableListOf<String>()
    private lateinit var appFiles: File
    private val context: ContextWrapper by lazy {
        val dir: File = appFiles
        object : ContextWrapper(null) { override fun getFilesDir(): File = dir }
    }

    @BeforeEach fun setUp() {
        appFiles = File(tmp, "files").apply { mkdirs() }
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

    @AfterEach fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        server.close()
    }

    private val supertonic get() = ModelManager.ttsModels(TtsModel.SUPERTONIC, supertonicLatentBuckets = true)

    @Test fun `all sixteen Supertonic files are pinned to one commit, not main`() {
        val files = ModelManager.ttsModels(TtsModel.SUPERTONIC)
        assertEquals(16, files.size)

        for (file in supertonic) {
            assertNotEquals("main", file.revision, "${file.filename} follows main")
            assertTrue(Regex("[0-9a-f]{40}").matches(file.revision), "${file.filename}: ${file.revision} is not a commit")
        }
        assertEquals(1, supertonic.map { it.revision }.toSet().size, "one commit for the whole set")
    }

    @Test fun `every Supertonic file has a SHA-256 to check it against`() {
        for (file in supertonic) {
            assertNotNull(file.sha256, "${file.filename} has no hash")
            assertTrue(Regex("[0-9a-f]{64}").matches(file.sha256!!), "${file.filename}: ${file.sha256}")
        }
        assertEquals(supertonic.size, supertonic.map { it.sha256 }.toSet().size, "no two files share a hash")
    }

    @Test fun `every Supertonic file has its published size, so the prompt isn't left to a 256 KB guess`() {
        for (file in supertonic) {
            assertNotEquals(256_000L, ModelManager.expectedBytes(file), "${file.filename} has no expected size")
        }
        // The four graphs are 396.8 MB between them.
        assertEquals(396_760_680L, listOf("duration_predictor", "text_encoder", "vector_estimator", "vocoder")
            .sumOf { name -> ModelManager.expectedBytes(supertonic.single { it.filename == "$name.tflite" }) })
    }

    @Test fun `the metered-network prompt for a Supertonic call states about 555 MB, not about 159 MB`() {
        val planned = ModelManager.plannedModelBytes(context, ttsModel = TtsModel.SUPERTONIC, enableEnhancer = false)

        assertTrue(planned in 550_000_000L..560_000_000L, "planned $planned bytes")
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

        assertTrue("Checksum mismatch" in failure.message.orEmpty(), failure.message)
        val dir = File(appFiles, ModelManager.modelDirName(ModelPrecision.INT8, SttModel.PARAKEET_EOU, SttBackend.ONNX, TtsModel.SUPERTONIC))
        assertFalse(File(dir, "duration_predictor.tflite").exists(), "the bad file is gone, so the next call fetches it again")
    }

    // T-244: the hash used to be checked after the file had been renamed into place, so a crash in
    // between left a file that was accepted on its size alone.
    @Test fun `a download that doesn't match its hash never reaches its final name`() {
        val dest = File(File(tmp, "dl").apply { mkdirs() }, "model.bin")

        val failure = assertThrows(IOException::class.java) {
            ModelManager.downloadFile(server.url("/m").toString(), dest, maxRetries = 1, sha256 = "0".repeat(64)) { _, _ -> }
        }

        assertTrue("Checksum mismatch" in failure.message.orEmpty(), failure.message)
        assertFalse(dest.exists(), "not even briefly: a crash now would leave it to be trusted")
        assertFalse(File(dest.parentFile, "model.bin.tmp").exists(), "the bad bytes are not kept to be resumed")
    }

    // The order is the point: checked after the rename, a mismatch is deleted too, so the test above
    // alone can't tell the two apart. What is being checked, when it is, is recorded here.
    @Test fun `the hash is checked on the partial file, before the rename into place`() {
        val dest = File(File(tmp, "dl3").apply { mkdirs() }, "model.bin")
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
        val dest = File(File(tmp, "dl2").apply { mkdirs() }, "model.bin")
        // The server sends 1000 bytes of 8.
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(1_000) { 8 })
            .joinToString("") { "%02x".format(it) }

        ModelManager.downloadFile(server.url("/m").toString(), dest, maxRetries = 1, sha256 = hash) { _, _ -> }

        assertEquals(1_000L, dest.length())
    }

    @Test fun `a file that matches its hash is accepted`() {
        val dir = File(tmp, "verify").apply { mkdirs() }
        File(dir, "hello.bin").writeText("hello")

        ModelManager.verifyModelChecksums(
            dir, mapOf("hello.bin" to "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
        )

        assertTrue(File(dir, "hello.bin").exists())
    }

    @Test fun `a Supertonic graph below its floor isn't a complete download`() {
        fun graph(name: String, size: Long) = File(File(tmp, name).apply { mkdirs() }, name).also { RandomAccessFile(it, "rw").use { f -> f.setLength(size) } }

        for ((name, floor) in listOf(
            "duration_predictor.tflite" to 3_000_000L, "text_encoder.tflite" to 30_000_000L,
            "vector_estimator.tflite" to 200_000_000L, "vocoder.tflite" to 90_000_000L,
        )) {
            assertFalse(ModelManager.isValidModel(graph(name, floor - 1), name), "$name at ${floor - 1} bytes")
            assertTrue(ModelManager.isValidModel(graph(name, floor), name), "$name at $floor bytes")
        }
    }
}
