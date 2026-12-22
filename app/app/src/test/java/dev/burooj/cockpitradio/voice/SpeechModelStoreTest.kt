package dev.burooj.cockpitradio.voice

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * T-230, Hydrogen's review of PR #5: edges of the speech-model download that a call joins.
 * A fake platform stands in for the phone's storage and network.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class SpeechModelStoreTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val platform = FakePlatform()
    private val store = SpeechModelStore(scope, platform)
    private val engine = VoiceEngine.Supertonic // Kokoro would also fetch voice files

    @After fun tearDown() = scope.cancel()

    @Test fun `a new download starts its progress at 0, not where the failed one stopped`() = runBlocking<Unit> {
        platform.ensure = { _, onPercent -> onPercent(60); error("the connection dropped") }
        val first = store.fetch(app, engine)
        assertTrue("the first download failed", runCatching { first.await() }.isFailure)
        assertEquals("the failed download's last progress", 60, store.percent(engine).value)

        val release = CompletableDeferred<Unit>()
        platform.ensure = { _, _ -> release.await(); "dir" }
        val second = store.fetch(app, engine)
        withTimeout(2_000) { while (store.percent(engine).value != 0) kotlinx.coroutines.yield() }
        assertEquals(0, store.percent(engine).value)
        release.complete(Unit)
        assertEquals("dir", second.await())
    }

    @Test fun `a download started on Wi-Fi and joined from mobile data asks first`() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        platform.ensure = { _, _ -> started.complete(Unit); release.await(); "dir" }
        platform.bytes = 330_000_000L
        platform.network = ModelNetwork.Unmetered
        assertNull("nothing to ask on Wi-Fi", store.consentNeeded(app, engine))
        val download = store.fetch(app, engine)
        withTimeout(2_000) { started.await() }
        assertTrue(store.downloading(engine))

        platform.network = ModelNetwork.Mobile
        val ask = store.consentNeeded(app, engine)
        assertNotNull("the rest would come over mobile data", ask)
        assertEquals(StoreConsent(330_000_000L, mobile = true), ask?.let { StoreConsent(it.bytes, it.mobile) })

        release.complete(Unit)
        download.await()
    }

    @Test fun `a download Burooj agreed to on mobile data can be joined without asking again`() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        platform.ensure = { _, _ -> release.await(); "dir" }
        platform.bytes = 330_000_000L
        platform.network = ModelNetwork.Mobile
        assertNotNull(store.consentNeeded(app, engine))
        store.consentGiven(engine)
        val download = store.fetch(app, engine)

        assertNull("joined with his agreement", store.consentNeeded(app, engine))

        release.complete(Unit)
        download.await()
        // The download is over: its agreement doesn't carry to the next one.
        platform.ensure = { _, _ -> "dir" }
        assertFalse(store.downloading(engine))
        assertNotNull("a later download asks again", store.consentNeeded(app, engine))
    }

    @Test fun `nothing is asked when nothing is left to fetch`() {
        platform.network = ModelNetwork.Mobile
        platform.bytes = 0
        assertNull(store.consentNeeded(app, engine))
    }

    // T-258: the phone leaves Wi-Fi while a download runs.

    /** A download that fetches a "megabyte" every few milliseconds until stopped; [fetched] counts them. */
    private fun slowDownload(fetched: java.util.concurrent.atomic.AtomicInteger) {
        platform.ensure = { _, onPercent ->
            while (true) {
                kotlinx.coroutines.delay(5)
                onPercent(fetched.incrementAndGet().coerceAtMost(99))
            }
            @Suppress("UNREACHABLE_CODE") "dir"
        }
    }

    private suspend fun awaitWatching() = withTimeout(2_000) { while (platform.changes.subscriptionCount.value == 0) kotlinx.coroutines.yield() }

    @Test fun `a download not agreed to stops when the network becomes metered, and asks again`() = runBlocking<Unit> {
        val fetched = java.util.concurrent.atomic.AtomicInteger()
        slowDownload(fetched)
        platform.bytes = 330_000_000L
        val download = store.fetch(app, engine)
        awaitWatching()
        withTimeout(2_000) { while (fetched.get() == 0) kotlinx.coroutines.yield() }

        platform.network = ModelNetwork.Mobile
        platform.changes.emit(ModelNetwork.Mobile)

        val failure = runCatching { withTimeout(2_000) { download.await() } }.exceptionOrNull()
        assertTrue("the download stopped asking for consent: $failure", failure is DownloadNeedsConsent)
        val atStop = fetched.get()
        Thread.sleep(100)
        assertEquals("no more was fetched once it stopped", atStop, fetched.get())
        assertFalse("it is no longer running", store.downloading(engine))
        val ask = store.consentNeeded(app, engine)
        assertEquals(StoreConsent(330_000_000L, mobile = true), ask?.let { StoreConsent(it.bytes, it.mobile) })
    }

    @Test fun `a download Burooj agreed to carries on when the network is metered`() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        platform.ensure = { _, _ -> release.await(); "dir" }
        platform.bytes = 330_000_000L
        platform.network = ModelNetwork.Mobile
        store.consentGiven(engine)
        val download = store.fetch(app, engine)
        awaitWatching()

        platform.changes.emit(ModelNetwork.OtherMetered)
        platform.changes.emit(ModelNetwork.Mobile)
        Thread.sleep(50)
        assertTrue("still running, no second ask", store.downloading(engine))
        assertNull(store.consentNeeded(app, engine))

        release.complete(Unit)
        assertEquals("dir", download.await())
    }

    @Test fun `a download on Wi-Fi is not stopped by Wi-Fi coming back`() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        platform.ensure = { _, _ -> release.await(); "dir" }
        val download = store.fetch(app, engine)
        awaitWatching()

        platform.changes.emit(ModelNetwork.Unmetered)
        Thread.sleep(50)
        assertTrue(store.downloading(engine))
        release.complete(Unit)
        assertEquals("dir", download.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a queued unmetered event cannot resume on a currently metered network`() = runTest {
        platform.network = ModelNetwork.OtherMetered
        val waiting = async { store.awaitUnmetered(app) }
        runCurrent()

        platform.changes.emit(ModelNetwork.Unmetered)
        runCurrent()
        assertFalse(waiting.isCompleted)

        platform.network = ModelNetwork.Unmetered
        platform.changes.emit(ModelNetwork.Unmetered)
        runCurrent()
        assertTrue(waiting.isCompleted)
        waiting.await()
    }

    @Test fun `a network that turns metered before the scheduled fetch reads no bytes`() = runTest {
        val downloadScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val scheduledStore = SpeechModelStore(downloadScope, platform)
        var fetched = false
        platform.ensure = { _, _ -> fetched = true; "dir" }
        try {
            platform.network = ModelNetwork.Unmetered
            val download = scheduledStore.fetch(app, engine)
            platform.network = ModelNetwork.OtherMetered

            val failure = runCatching { download.await() }.exceptionOrNull()
            assertTrue("the store asks again: $failure", failure is DownloadNeedsConsent)
            assertFalse("the platform did not start the transfer", fetched)
        } finally {
            downloadScope.cancel()
        }
    }

    private data class StoreConsent(val bytes: Long, val mobile: Boolean)

    private class FakePlatform : ModelPlatform {
        @Volatile var network = ModelNetwork.Unmetered
        @Volatile var bytes = 1L
        @Volatile var ensure: suspend (VoiceEngine, (Int) -> Unit) -> String = { _, _ -> "dir" }
        override fun bytesToFetch(context: Context, engine: VoiceEngine) = bytes
        override fun network(context: Context) = network
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<ModelNetwork>(extraBufferCapacity = 8)
        override fun networkChanges(context: Context): kotlinx.coroutines.flow.Flow<ModelNetwork> = changes
        override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit) = ensure(engine, onPercent)
    }
}
