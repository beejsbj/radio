package audio.soniqo.speech

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Radio's one change to soniqo's copy (UPSTREAM.md): an interrupted first model download resumes
 * where it stopped, instead of being wiped and fetched again from byte 0 (about 330 MB).
 */
class ModelResumeTest {
    @TempDir lateinit var tmp: File

    private val server = MockWebServer()
    private val requests = mutableListOf<Pair<String, String?>>()

    /** Every file is [SIZE] bytes; a Range request gets the rest of it. */
    private val files = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.url.encodedPath
            val range = request.headers["Range"]
            synchronized(requests) { requests += path to range }
            val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L
            val body = ByteArray((SIZE - from).toInt()) { 8 }
            return if (range == null) {
                MockResponse.Builder().code(200).body(okio.Buffer().write(body)).build()
            } else {
                MockResponse.Builder().code(206)
                    .addHeader("Content-Range", "bytes $from-${SIZE - 1}/$SIZE")
                    .body(okio.Buffer().write(body)).build()
            }
        }
    }

    private lateinit var appFiles: File
    private val context: ContextWrapper by lazy {
        val dir: File = appFiles
        object : ContextWrapper(null) { override fun getFilesDir(): File = dir }
    }
    private val modelDir: File by lazy { File(appFiles, "models") }

    @BeforeEach fun setUp() {
        appFiles = File(tmp, "files").apply { mkdirs() }
        server.dispatcher = files
        server.start()
        ModelManager.endpoint = server.url("/").toString()
    }

    @AfterEach fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        server.close()
    }

    /** Radio's call (VoiceFront.prepare): soniqo's defaults without the enhancer. */
    private fun ensure() = runBlocking { ModelManager.ensureModels(context, enableEnhancer = false) }

    private fun rangeFor(filename: String): String? =
        synchronized(requests) { requests.single { it.first.endsWith("/$filename") }.second }

    @Test fun `a first download cut short resumes its partial files by Range`() {
        // What a first call that ended mid-download leaves: partial .tmp files and no markers yet.
        modelDir.mkdirs()
        File(modelDir, "silero-vad.onnx.tmp").writeBytes(ByteArray(400) { 8 })
        File(modelDir, "kokoro-e2e.onnx.data.tmp").writeBytes(ByteArray(300) { 8 })

        ensure()

        assertEquals("bytes=400-", rangeFor("silero-vad.onnx"))
        assertEquals("bytes=300-", rangeFor("kokoro-e2e.onnx.data"), "the Kokoro weights resume too")
        assertEquals(SIZE, File(modelDir, "kokoro-e2e.onnx.data").length())
    }

    @Test fun `the markers are written before the download, so a second interruption resumes too`() {
        var markersAtFirstRequest: List<String>? = null
        val serve = files
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (markersAtFirstRequest == null) {
                    markersAtFirstRequest = listOf("version.txt", "model-set.txt", "kokoro-revision.txt")
                        .map { File(modelDir, it).takeIf(File::exists)?.readText()?.trim() ?: "(missing)" }
                }
                return serve.dispatch(request)
            }
        }

        ensure()

        assertEquals(
            listOf(
                "6",
                ModelManager.modelSetKey(ModelPrecision.INT8, SttModel.PARAKEET_EOU, SttBackend.ONNX, TtsModel.KOKORO_SHORT_TURN),
                KokoroPack.MULTILINGUAL.revision,
            ),
            markersAtFirstRequest,
        )
    }

    @Test fun `a cache from an older model version is still cleared`() {
        modelDir.mkdirs()
        File(modelDir, "version.txt").writeText("5")
        File(modelDir, "silero-vad.onnx.tmp").writeBytes(ByteArray(400) { 8 })

        ensure()

        assertNull(rangeFor("silero-vad.onnx"), "the stale partial was discarded, so the file is fetched whole")
    }

    private companion object {
        const val SIZE = 1_000L
    }
}
