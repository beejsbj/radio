package dev.burooj.cockpitradio.voice

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        val release = CompletableDeferred<Unit>()
        platform.ensure = { _, _ -> release.await(); "dir" }
        platform.bytes = 330_000_000L
        platform.network = ModelNetwork.Unmetered
        assertNull("nothing to ask on Wi-Fi", store.consentNeeded(app, engine))
        val download = store.fetch(app, engine)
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

    private data class StoreConsent(val bytes: Long, val mobile: Boolean)

    private class FakePlatform : ModelPlatform {
        @Volatile var network = ModelNetwork.Unmetered
        @Volatile var bytes = 1L
        @Volatile var ensure: suspend (VoiceEngine, (Int) -> Unit) -> String = { _, _ -> "dir" }
        override fun bytesToFetch(context: Context, engine: VoiceEngine) = bytes
        override fun network(context: Context) = network
        override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit) = ensure(engine, onPercent)
    }
}
