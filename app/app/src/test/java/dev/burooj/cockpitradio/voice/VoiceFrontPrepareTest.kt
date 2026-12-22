package dev.burooj.cockpitradio.voice

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** T-230: what a call hears while its speech models are fetched, and when the fetch fails or isn't agreed to. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontPrepareTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val heard = CopyOnWriteArrayList<String>()
    private var consent = true
    private var network = ModelNetwork.Unmetered
    private var ensured = 0
    private var failWith: Exception? = null
    /** The first fetch is stopped because the network turned metered (T-258); later ones go through. */
    private var stopFirstFetch = false
    private var buildWith: () -> Nothing = { error("not reached in these tests") }

    private val store = SpeechModelStore(scope, object : ModelPlatform {
        override fun bytesToFetch(context: Context, engine: VoiceEngine) = 330_000_000L
        override fun network(context: Context) = network
        override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String {
            ensured++
            failWith?.let { throw it }
            if (stopFirstFetch && ensured == 1) throw DownloadNeedsConsent(SpeechModelStore.Consent(100_000_000L, mobile = true))
            return "/no/such/models"
        }
    })

    private val voice = VoiceFront(
        app, scope, System::currentTimeMillis,
        object : VoiceFront.Listener {
            override fun onModelsProgress(percent: Int) {}
            override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = consent
            override suspend fun awaitDownloadDecision(
                consent: SpeechModelStore.Consent, paused: Boolean, awaitUnmetered: suspend () -> Unit,
            ): VoiceFront.DownloadDecision {
                heard += "${if (paused) "paused" else "consent"}:${consent.bytes}:${consent.mobile}"
                return super.awaitDownloadDecision(consent, paused, awaitUnmetered)
            }
            override fun onReady() { heard += "ready" }
            override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
            override fun onEndOfTurn() {}
            override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
            override fun onInterrupted(reason: String) {}
            override fun onProblem(message: String) { heard += "problem:$message" }
            override fun onModelsFailed(message: String) { heard += "failed:$message" }
        },
        engine = VoiceEngine.Supertonic, // The fake download needs no separate Kokoro voice files.
        buildPipeline = { buildWith() },
        models = store,
    )

    @After fun tearDown() = scope.cancel()

    @Test fun `a download that fails is reported as the models failing, not as a passing problem`() = runBlocking<Unit> {
        failWith = java.io.IOException("the connection dropped")
        voice.prepare()
        assertEquals(listOf("failed:Speech models failed to load: the connection dropped"), heard.toList())
    }

    // T-259 (Opus, PR #30): an Error from the native side (a library that isn't there) is a failure to
    // report, not a crash; only running out of memory is left to take the process down.
    @Test fun `a native library that is missing is reported as the models failing, not a crash`() = runBlocking<Unit> {
        buildWith = { throw UnsatisfiedLinkError("libspeech_android.so not found") }
        voice.prepare()
        assertEquals(listOf("failed:Speech models failed to load: libspeech_android.so not found"), heard.toList())
    }

    @Test fun `running out of memory is not swallowed into a report`() = runBlocking<Unit> {
        buildWith = { throw OutOfMemoryError("heap") }
        val thrown = try { voice.prepare(); null } catch (e: OutOfMemoryError) { e }
        assertEquals("heap", thrown?.message)
        assertTrue("nothing was reported as a failed load", heard.none { it.startsWith("failed:") })
    }

    // PR #34 round 2 (Opus): every VirtualMachineError is the process's trouble, not a failed load.
    @Test fun `a stack overflow is not swallowed into a report`() = runBlocking<Unit> {
        buildWith = { throw StackOverflowError("deep") }
        val thrown = try { voice.prepare(); null } catch (e: StackOverflowError) { e }
        assertEquals("deep", thrown?.message)
        assertTrue("nothing was reported as a failed load", heard.none { it.startsWith("failed:") })
    }

    @Test fun `an internal error of the machine is not swallowed into a report`() = runBlocking<Unit> {
        buildWith = { throw InternalError("jvm") }
        val thrown = try { voice.prepare(); null } catch (e: InternalError) { e }
        assertEquals("jvm", thrown?.message)
        assertTrue(heard.none { it.startsWith("failed:") })
    }

    @Test fun `a metered network asks first, and a no downloads nothing`() = runBlocking<Unit> {
        network = ModelNetwork.Mobile
        consent = false
        voice.prepare()
        assertEquals(listOf("consent:330000000:true"), heard.toList())
        assertEquals("nothing was fetched", 0, ensured)
    }

    @Test fun `a download stopped by a metered network asks again, and a yes resumes it`() = runBlocking<Unit> {
        stopFirstFetch = true
        voice.prepare() // starts on Wi-Fi; then the network turns to mobile data and the fetch is stopped
        assertEquals("asked once, as a pause with what is left", "paused:100000000:true", heard.first())
        assertEquals("fetched again after the yes", 2, ensured)
        assertTrue(heard.last().contains("not reached in these tests"))
    }

    @Test fun `a download stopped by a metered network and then refused fetches no more`() = runBlocking<Unit> {
        stopFirstFetch = true
        consent = false
        voice.prepare()
        assertEquals(listOf("paused:100000000:true"), heard.toList())
        assertEquals("only the first fetch", 1, ensured)
    }

    @Test fun `a yes on a metered network fetches`() = runBlocking<Unit> {
        network = ModelNetwork.Mobile
        voice.prepare()
        assertTrue(heard.first().startsWith("consent:"))
        assertEquals("fetched once", 1, ensured)
        // The models were fetched; what follows (building the pipeline) is not these tests' business.
        assertTrue(heard.last().contains("not reached in these tests"))
    }

    @Test fun `an unmetered network downloads without asking`() = runBlocking<Unit> {
        voice.prepare()
        assertFalse(heard.any { it.startsWith("consent:") })
        assertEquals(1, ensured)
    }
}
