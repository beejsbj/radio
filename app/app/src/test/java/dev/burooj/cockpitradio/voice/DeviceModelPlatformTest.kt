package dev.burooj.cockpitradio.voice

import android.app.Application
import android.content.Context
import audio.soniqo.speech.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * T-258 (PR #39 round 2): the real download, [DeviceModelPlatform.ensure], against a local server,
 * with the network changes driven by the test. The store's own tests use a fake `ensure`; these hold
 * the part only the real one has: that a stop reaches the read loop, and where it may not.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class DeviceModelPlatformTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val requests = mutableListOf<String>()
    private val changes = MutableSharedFlow<ModelNetwork>(extraBufferCapacity = 8)
    private val real = DeviceModelPlatform()

    /** The real download and bytes, on a network the test controls. Supertonic's files have no voices to fetch after them. */
    private val platform = object : ModelPlatform by real {
        override fun network(context: Context) = ModelNetwork.Unmetered
        override fun networkChanges(context: Context): Flow<ModelNetwork> = changes
    }
    private val store = SpeechModelStore(scope, platform)

    @Before fun setUp() {
        // Whatever is asked for, a 3 MB file, handed out slowly (1 MB in 150 ms), so a download is still under way
        // when the network changes. Not a real model: Supertonic's hash check turns it away if it ever finishes.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requests) { requests += request.url.encodedPath }
                return MockResponse.Builder().code(200)
                    .body(Buffer().write(ByteArray(SIZE) { 8 }))
                    .throttleBody(1_000_000, 150, TimeUnit.MILLISECONDS)
                    .build()
            }
        }
        server.start()
        ModelManager.endpoint = server.url("/").toString()
    }

    @After fun tearDown() {
        ModelManager.endpoint = ModelManager.DEFAULT_ENDPOINT
        scope.cancel()
        server.close()
    }

    private fun progress(bytes: Long, fileTotal: Long) = ModelManager.Progress(
        file = "f", bytesDownloaded = bytes, fileTotalBytes = fileTotal, totalFiles = 1, completed = 0,
    )

    // The report after a file's last byte comes before its check and rename: a stop there leaves a whole
    // .tmp that the next Range request is refused for (416). It carries nothing more over the network anyway.
    @Test fun `the report after a file's last byte is not a place to stop`() {
        assertTrue("mid-file", real.stopCheckApplies(progress(1_000_000, 3_000_000)))
        assertTrue("the start of a file", real.stopCheckApplies(progress(0, 3_000_000)))
        assertFalse("the last byte has arrived", real.stopCheckApplies(progress(3_000_000, 3_000_000)))
        assertTrue("a file of unknown length can't be told from the end", real.stopCheckApplies(progress(3_000_000, 0)))
    }

    @Test fun `the real download stops soon after the network turns metered, and keeps what it fetched`() = runBlocking<Unit> {
        val download = store.fetch(app, VoiceEngine.Supertonic)
        withTimeout(5_000) { while (synchronized(requests) { requests.isEmpty() }) kotlinx.coroutines.delay(10) }
        withTimeout(5_000) { while (changes.subscriptionCount.value == 0) kotlinx.coroutines.delay(10) }
        // Let some bytes land in the .tmp first, so "keeps what it fetched" means something.
        withTimeout(5_000) { while (tmpFiles().none { it.length() > 0 }) kotlinx.coroutines.delay(10) }

        changes.emit(ModelNetwork.Mobile)

        val failure = runCatching { withTimeout(10_000) { download.await() } }.exceptionOrNull()
        assertTrue("it stopped to ask: $failure", failure is DownloadNeedsConsent)
        assertEquals("no second file was asked for", 1, synchronized(requests) { requests.size })
        val kept = tmpFiles()
        assertEquals("one partial file is kept", 1, kept.size)
        assertTrue("and it is partial: ${kept.single().length()} of $SIZE", kept.single().length() in 1 until SIZE.toLong())
        assertFalse("it is no longer running", store.downloading(VoiceEngine.Supertonic))
    }

    private fun tmpFiles() = app.filesDir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()

    private companion object { const val SIZE = 3_000_000 }
}
