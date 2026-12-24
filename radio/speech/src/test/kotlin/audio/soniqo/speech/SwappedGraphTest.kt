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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * T-231's adapter A/B puts a different graph (the wrapped dynamic Kokoro graph, a small proto beside its weights
 * file) at the cached path of `kokoro-e2e-realtime.onnx` in a debug build, with `adb`. This pins down what the
 * model manager does with such a file: it keeps it, if the file clears the size floor and starts like an ONNX model
 * (`isValidModel`: 1,000,000 bytes for this name, and a first byte of 0x08), and the pinned revision marker still
 * matches; nothing hashes it or compares it with the size the server
 * announces. The adapter's first build was 985,749 bytes, under the floor, and the manager would have fetched it
 * again; `make_adapter.py` now pads its graph file past the floor.
 */
class SwappedGraphTest {
    @TempDir lateinit var tmp: File

    private val server = MockWebServer()
    private val requested = mutableListOf<String>()
    private lateinit var appFiles: File
    private val modelDir: File by lazy { File(appFiles, "models") }
    private val context: ContextWrapper by lazy {
        val dir: File = appFiles
        object : ContextWrapper(null) { override fun getFilesDir(): File = dir }
    }

    @BeforeEach fun setUp() {
        appFiles = File(tmp, "files").apply { mkdirs() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requested) { requested += request.url.encodedPath }
                return MockResponse.Builder().code(200).body(okio.Buffer().write(ByteArray(SIZE) { 8 })).build()
            }
        }
        server.start()
        ModelManager.endpoint = server.url("/").toString()
    }

    @AfterEach fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        server.close()
    }

    /** Radio's call (SpeechModels): soniqo's defaults with Smart Turn and without the enhancer. Returns the folder the call loads from. */
    private fun ensure(): String =
        runBlocking { ModelManager.ensureModels(context, enableSmartTurn = true, enableEnhancer = false) }

    private fun fetchedGraph() = synchronized(requested) { requested.any { it.endsWith("/kokoro-e2e-realtime.onnx") } }

    /** A sparse stand-in of [bytes] that starts the way a serialized ONNX model does (0x08 0x09: ir_version 9). */
    private fun swapGraph(bytes: Long, head: ByteArray = ONNX_HEAD): File {
        val graph = File(modelDir, "kokoro-e2e-realtime.onnx")
        RandomAccessFile(graph, "rw").use {
            it.setLength(bytes)
            it.seek(0)
            it.write(head)
        }
        return graph
    }

    @Test fun `a graph swapped in at the cached path is kept, not fetched again`() {
        // The folder the call loads its Kokoro graph from is files/models, not files/models_tts (the speech-only path).
        assertEquals(modelDir.absolutePath, ensure())
        val graph = swapGraph(ADAPTER_GRAPH_BYTES)
        synchronized(requested) { requested.clear() }

        ensure()

        assertFalse(fetchedGraph(), "the swapped graph was not downloaded again")
        assertEquals(ADAPTER_GRAPH_BYTES, graph.length())
        assertEquals(ONNX_HEAD.toList(), graph.inputStream().use { it.readNBytes(4) }.toList())
        assertTrue(ModelManager.isValidModel(graph, "kokoro-e2e-realtime.onnx", KokoroPack.MULTILINGUAL.repo))
    }

    @Test fun `the adapter's first build, 985,749 bytes, was under the floor and would have been fetched again`() {
        ensure()
        val graph = swapGraph(FIRST_BUILD_BYTES)
        synchronized(requested) { requested.clear() }

        ensure()

        assertTrue(fetchedGraph(), "under the 1,000,000-byte floor the graph is replaced")
        assertEquals(SIZE.toLong(), graph.length())
    }

    @Test fun `control - a file that does not start like an ONNX model is fetched again`() {
        ensure()
        val graph = swapGraph(ADAPTER_GRAPH_BYTES, byteArrayOf(1, 2, 3, 4))
        synchronized(requested) { requested.clear() }

        ensure()

        assertTrue(fetchedGraph(), "the model manager checks the first byte")
        assertEquals(SIZE.toLong(), graph.length())
    }

    private companion object {
        val ONNX_HEAD = byteArrayOf(0x08, 0x09, 0x12, 0x07)

        const val SIZE = 1_000

        /** Either `make_adapter.py` build (`--style ref` or `table`), padded: its graph file is 1,100,081 bytes. */
        const val ADAPTER_GRAPH_BYTES = 1_100_081L

        /** The same graph before the padding. */
        const val FIRST_BUILD_BYTES = 985_749L
    }
}
