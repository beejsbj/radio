package dev.burooj.cockpitradio.update

import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.HermesBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The backend client's update routes against the plugin's recorded `app/latest` and a served APK. */
class UpdateSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" })
    }

    @After fun tearDown() = server.close()

    @Test fun `reads the latest build the plugin recorded, with the device key`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(Fixtures.read("app-latest.json")).build())

        val build = backend.latestBuild()!!

        assertEquals(238L, build.versionCode)
        assertEquals("0.1.238+4ea73ca", build.versionName)
        assertEquals("4ea73ca", build.shortSha)
        assertEquals(64, build.sha256.length)
        assertTrue(build.size > 0)
        assertEquals("T-232: History keeps a message's kind", build.summary)
        val request = server.takeRequest()
        assertEquals("/cockpit/v0/app/latest", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
    }

    @Test fun `no published build is null, not an error`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(404).addHeader("Content-Type", "application/json")
                .body("""{"error":{"code":"no_app_build","message":"No Radio build has been published here yet."}}""").build(),
        )
        assertNull(backend.latestBuild())
    }

    @Test fun `a refused key stays an error`() = runTest {
        server.enqueue(MockResponse.Builder().code(401).body("""{"error":{"code":"unauthorized","message":"x"}}""").build())
        try {
            backend.latestBuild()
            fail("expected Unauthorized")
        } catch (e: BackendException.Unauthorized) {
        }
    }

    @Test fun `downloads the apk bytes and reports progress`() = runTest {
        val bytes = ByteArray(500_000) { (it % 251).toByte() }
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "application/vnd.android.package-archive")
                .body(Buffer().write(bytes)).build(),
        )
        val out = tmp.newFile()
        val seen = mutableListOf<Long>()

        backend.downloadApk(AppBuild(1, "n", "a".repeat(40), "b".repeat(64), bytes.size.toLong(), "s"), out) { seen += it }

        assertTrue(bytes.contentEquals(out.readBytes()))
        assertEquals(bytes.size.toLong(), seen.last())
        assertEquals("/cockpit/v0/app/apk", server.takeRequest().url.encodedPath)
    }

    @Test fun `a dropped connection mid-download is the network, not a corrupt file`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Length", "1000000")
                .body(Buffer().write(ByteArray(1000))).onResponseBody(mockwebserver3.SocketEffect.ShutdownConnection).build(),
        )
        try {
            backend.downloadApk(AppBuild(1, "n", "a".repeat(40), "b".repeat(64), 1_000_000, "s"), tmp.newFile()) {}
            fail("expected Unreachable")
        } catch (e: BackendException.Unreachable) {
        }
    }

    @Test fun `a server that keeps sending is cut off just past the published size`() = runTest {
        val bytes = ByteArray(2_000_000) { 7 }
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(bytes)).build())
        val out = tmp.newFile()

        backend.downloadApk(AppBuild(1, "n", "a".repeat(40), "b".repeat(64), 100_000, "s"), out) {}

        assertEquals("the published size, plus the one byte that proves it is too big", 100_001L, out.length())
    }

    @Test fun `a reply missing a field is a plain error naming the field`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"contract":"v0","version_code":5}""").build())
        try {
            backend.latestBuild()
            fail("expected BadAnswer")
        } catch (e: BackendException.BadAnswer) {
            assertTrue(e.message, "version_name" in e.message!!)
            assertTrue(e.message, "NullPointerException" !in e.message!!)
        }
    }

    @Test fun `a reply that is not an object is a plain error too`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""["not","a build"]""").build())
        try {
            backend.latestBuild()
            fail("expected BadAnswer")
        } catch (e: BackendException.BadAnswer) {
        }
    }

    @Test fun `cancelling stops a transfer at once, though the server keeps sending`() = runBlocking {
        val bytes = ByteArray(600_000) { 5 }
        // 600 kB at 10 kB a second: a minute, unless the cancel really cuts the connection.
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(bytes)).throttleBody(10_000, 1, java.util.concurrent.TimeUnit.SECONDS).build())
        val started = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            backend.downloadApk(AppBuild(1, "n", "a".repeat(40), "b".repeat(64), bytes.size.toLong(), "s"), tmp.newFile()) { started.complete(Unit) }
        }
        withTimeout(10_000) { started.await() }

        val began = System.nanoTime()
        withTimeout(8_000) { job.cancelAndJoin() }

        assertTrue("stopped within seconds, not after the transfer", (System.nanoTime() - began) < 6_000_000_000L)
    }
}
