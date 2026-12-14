package audio.soniqo.speech

import kotlinx.coroutines.CancellationException
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * T-258: Radio stops a model download by throwing [CancellationException] out of the progress
 * callback (the app checks its job there). That has to leave the file's partial `.tmp` in place,
 * and not count as a failure to retry, so the next download resumes by Range instead of starting over.
 * Nothing in soniqo's copy is changed for it; this test holds the behaviour it relies on.
 */
class ModelStopTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val requests = mutableListOf<String?>()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.headers["Range"]
                synchronized(requests) { requests += range }
                val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L
                // As RFC 9110, Hugging Face and S3 do: a range that starts at or past the end can't be satisfied.
                if (from >= SIZE) return MockResponse.Builder().code(416).addHeader("Content-Range", "bytes */$SIZE").build()
                val body = okio.Buffer().write(ByteArray((SIZE - from).toInt()) { 8 })
                return if (range == null) MockResponse.Builder().code(200).body(body).build()
                else MockResponse.Builder().code(206).addHeader("Content-Range", "bytes $from-${SIZE - 1}/$SIZE").body(body).build()
            }
        }
        server.start()
    }

    @After fun tearDown() = server.close()

    @Test fun `a download stopped from its progress callback keeps its partial file, and the next one resumes it`() {
        val dest = File(tmp.newFolder("models"), "model.bin")
        val partial = File(dest.parentFile, "model.bin.tmp")

        var thrown: Throwable? = null
        try {
            ModelManager.downloadFile(server.url("/model.bin").toString(), dest, maxRetries = 3, retryDelayMs = 1) { downloaded, _ ->
                if (downloaded >= 1_000_000) throw CancellationException("stopped")
            }
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue("the stop came out as itself, not as a failed download: $thrown", thrown is CancellationException)
        assertEquals("one request: a stop isn't retried", 1, synchronized(requests) { requests.size })
        assertTrue("the partial file is kept", partial.exists() && partial.length() in 1..SIZE.toLong() - 1)
        assertTrue("the file isn't there yet", !dest.exists())

        val kept = partial.length()
        ModelManager.downloadFile(server.url("/model.bin").toString(), dest, maxRetries = 3, retryDelayMs = 1) { _, _ -> }
        assertEquals("the next one asks only for the rest", "bytes=$kept-", synchronized(requests) { requests.last() })
        assertEquals(SIZE.toLong(), dest.length())
    }

    // PR #39 round 2 (Opus, Haiku): downloadFile reports progress once more after the whole body is read and
    // before the size check and the rename. A stop there leaves the whole file in .tmp, and the next try asked
    // for `bytes=<size>-`, which a real server answers 416: it failed after every retry, for ever.
    @Test fun `a file left whole in its tmp by a stop at the end downloads again, from the start`() {
        val dest = File(tmp.newFolder("models"), "voice.bin")
        val partial = File(dest.parentFile, "voice.bin.tmp")
        var reports = 0
        val stop = runCatching {
            ModelManager.downloadFile(server.url("/voice.bin").toString(), dest, maxRetries = 3, retryDelayMs = 1) { downloaded, _ ->
                // The last report of the file: all of it has arrived.
                if (downloaded >= SIZE && ++reports >= 1) throw CancellationException("stopped at the end")
            }
        }.exceptionOrNull()
        assertTrue("stopped: $stop", stop is CancellationException)
        assertEquals("the whole file is in .tmp", SIZE.toLong(), partial.length())

        ModelManager.downloadFile(server.url("/voice.bin").toString(), dest, maxRetries = 3, retryDelayMs = 1) { _, _ -> }

        assertEquals("the file was fetched whole again", SIZE.toLong(), dest.length())
        assertTrue("no partial file is left", !partial.exists())
        val asked = synchronized(requests) { requests.toList() }
        assertEquals("asked past the end first, then without a Range", listOf(null, "bytes=$SIZE-", null), asked)
    }

    private companion object { const val SIZE = 3_000_000 }
}
