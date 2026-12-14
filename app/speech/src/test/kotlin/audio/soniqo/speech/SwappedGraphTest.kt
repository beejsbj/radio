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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * T-231's adapter A/B puts a different graph (the wrapped dynamic Kokoro graph, a small proto beside its weights
 * file) at the cached path of `kokoro-e2e-realtime.onnx` in a debug build, with `adb`. This pins down what the
 * model manager does with such a file: it keeps it, if the file clears the size floor. The only rules a cached
 * model file meets are that it exists and is over a size floor (`MIN_SIZES`, 1,000,000 bytes for this name), and
 * that the pinned revision marker still matches; nothing hashes it or compares it with the size the server
 * announces. The adapter's first build was 985,749 bytes, under the floor, and the manager would have fetched it
 * again; `make_adapter.py` now pads its graph file past the floor.
 */
class SwappedGraphTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val requested = mutableListOf<String>()
    private lateinit var appFiles: File
    private val modelDir: File by lazy { File(appFiles, "models") }
    private val context: ContextWrapper by lazy {
        val dir: File = appFiles
        object : ContextWrapper(null) { override fun getFilesDir(): File = dir }
    }

    @Before fun setUp() {
        appFiles = tmp.newFolder("files")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requested) { requested += request.url.encodedPath }
                return MockResponse.Builder().code(200).body(okio.Buffer().write(ByteArray(SIZE) { 8 })).build()
            }
        }
        server.start()
        ModelManager.endpoint = server.url("/").toString()
    }

    @After fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        server.close()
    }

    /** Radio's call (VoiceFront.prepare): soniqo's defaults without the enhancer. */
    private fun ensure() = runBlocking { ModelManager.ensureModels(context, enableEnhancer = false) }

    private fun fetchedGraph() = synchronized(requested) { requested.any { it.endsWith("/kokoro-e2e-realtime.onnx") } }

    private fun swapGraph(bytes: Long): File {
        val graph = File(modelDir, "kokoro-e2e-realtime.onnx")
        RandomAccessFile(graph, "rw").use {
            it.setLength(bytes) // sparse: the content does not matter to the manager
            it.seek(0)
            it.write(byteArrayOf(1, 2, 3, 4))
        }
        return graph
    }

    @Test fun `a graph swapped in at the cached path is kept, not fetched again`() {
        ensure()
        val graph = swapGraph(ADAPTER_GRAPH_BYTES)
        synchronized(requested) { requested.clear() }

        ensure()

        assertFalse("the swapped graph was not downloaded again", fetchedGraph())
        assertEquals(ADAPTER_GRAPH_BYTES, graph.length())
        assertEquals(listOf<Byte>(1, 2, 3, 4), graph.readBytes().take(4))
        assertTrue(ModelManager.isValidModel(graph, "kokoro-e2e-realtime.onnx", KokoroPack.MULTILINGUAL.repo))
    }

    @Test fun `the adapter's first build, 985,749 bytes, was under the floor and would have been fetched again`() {
        ensure()
        val graph = swapGraph(FIRST_BUILD_BYTES)
        synchronized(requested) { requested.clear() }

        ensure()

        assertTrue("under the 1,000,000-byte floor the graph is replaced", fetchedGraph())
        assertEquals(SIZE.toLong(), graph.length())
    }

    private companion object {
        const val SIZE = 1_000

        /** `make_adapter.py --style table`, padded: its graph file is just over 1,100,000 bytes. */
        const val ADAPTER_GRAPH_BYTES = 1_100_064L

        /** The same graph before the padding. */
        const val FIRST_BUILD_BYTES = 985_749L
    }
}
