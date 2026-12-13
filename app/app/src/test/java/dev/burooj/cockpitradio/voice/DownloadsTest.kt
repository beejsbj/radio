package dev.burooj.cockpitradio.voice

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether a call must ask before downloading depends on its own engine's download, not on any
 * engine's: a Kokoro download in flight is no consent to fetch Supertonic's 555 MB (T-212 review, finding 3).
 */
class DownloadsTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val downloads = Downloads<VoiceEngine, String>(scope)

    @After fun tearDown() = scope.cancel()

    @Test fun `nothing is downloading until something is started`() {
        assertFalse(downloads.isActive(VoiceEngine.Kokoro))
        assertFalse(downloads.isActive(VoiceEngine.Supertonic))
    }

    @Test fun `a Kokoro download in flight doesn't make Supertonic's look started`() {
        val gate = CompletableDeferred<Unit>()

        downloads.start(VoiceEngine.Kokoro) { gate.await(); "kokoro dir" }

        assertTrue(downloads.isActive(VoiceEngine.Kokoro))
        assertFalse("Supertonic hasn't been asked to download", downloads.isActive(VoiceEngine.Supertonic))
        gate.complete(Unit)
    }

    @Test fun `asking again for an engine already downloading joins it`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val runs = AtomicInteger()

        val first = downloads.start(VoiceEngine.Supertonic) { runs.incrementAndGet(); gate.await(); "supertonic dir" }
        val second = downloads.start(VoiceEngine.Supertonic) { runs.incrementAndGet(); "another" }
        gate.complete(Unit)

        assertSame(first, second)
        assertEquals("supertonic dir", second.await())
        assertEquals(1, runs.get())
    }

    @Test fun `once finished, an engine is not downloading and can start again`() = runBlocking {
        downloads.start(VoiceEngine.Kokoro) { "first" }.await()

        assertFalse(downloads.isActive(VoiceEngine.Kokoro))
        assertEquals("second", downloads.start(VoiceEngine.Kokoro) { "second" }.await())
    }

    @Test fun `each engine has its own download`() = runBlocking {
        val kokoro = downloads.start(VoiceEngine.Kokoro) { "kokoro dir" }
        val supertonic = downloads.start(VoiceEngine.Supertonic) { "supertonic dir" }

        assertEquals("kokoro dir", kokoro.await())
        assertEquals("supertonic dir", supertonic.await())
    }
}
