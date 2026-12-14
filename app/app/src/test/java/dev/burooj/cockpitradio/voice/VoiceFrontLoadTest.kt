package dev.burooj.cockpitradio.voice

import android.app.Application
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * T-230, Hydrogen's review of PR #5: ending a call while its speech models are still loading must
 * not leak the native pipeline. The pipeline's constructor can't be interrupted, so it finishes
 * after End call; the finished pipeline has to be closed, whichever way the call ended.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontLoadTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val building = CountDownLatch(1)
    private val finishBuilding = CountDownLatch(1)
    private val pipelines = mutableListOf<LoadedPipeline>()
    private val ready = AtomicInteger()

    /** A pipeline factory that, like the native constructor, can't be interrupted: it returns when [finishBuilding] says. */
    private val voice = VoiceFront(
        app, scope, System::currentTimeMillis,
        object : VoiceFront.Listener {
            override fun onModelsProgress(percent: Int) {}
            override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
            override fun onReady() { ready.incrementAndGet() }
            override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
            override fun onEndOfTurn() {}
            override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
            override fun onInterrupted(reason: String) {}
            override fun onProblem(message: String) {}
        },
        buildPipeline = { _: SpeechConfig ->
            building.countDown()
            finishBuilding.await(10, TimeUnit.SECONDS)
            LoadedPipeline().also { synchronized(pipelines) { pipelines += it } }
        },
    )

    @After fun tearDown() {
        finishBuilding.countDown()
        scope.cancel()
    }

    private fun loadInBackground(): Job = scope.launch { voice.load("/no/such/models") }

    @Test fun `ending the call while the pipeline is being built closes the pipeline`() {
        loadInBackground()
        assertTrue("the pipeline is being built", building.await(2, TimeUnit.SECONDS))

        // End call: the front closes, then the call's scope is cancelled (CallRuntime.finish).
        voice.close()
        scope.cancel()
        finishBuilding.countDown()

        val pipeline = awaitPipeline()
        assertTrue("the finished pipeline was closed", pipeline.closed.await(2, TimeUnit.SECONDS))
        assertEquals("closed once", 1, pipeline.closes.get())
        assertEquals("nobody was told it was ready", 0, ready.get())
    }

    @Test fun `a cancelled scope alone, before close, still closes the pipeline`() {
        loadInBackground()
        assertTrue("the pipeline is being built", building.await(2, TimeUnit.SECONDS))

        scope.cancel()
        finishBuilding.countDown()

        val pipeline = awaitPipeline()
        assertTrue("the finished pipeline was closed", pipeline.closed.await(2, TimeUnit.SECONDS))
        assertEquals("closed once", 1, pipeline.closes.get())
        assertEquals("nobody was told it was ready", 0, ready.get())
    }

    @Test fun `a call that stays up keeps the pipeline`() {
        val job = loadInBackground()
        assertTrue("the pipeline is being built", building.await(2, TimeUnit.SECONDS))
        finishBuilding.countDown()
        val pipeline = awaitPipeline()
        val deadline = System.currentTimeMillis() + 2_000
        while (ready.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5)

        assertEquals("told it was ready", 1, ready.get())
        assertFalse("the pipeline stays open", pipeline.closed.await(200, TimeUnit.MILLISECONDS))
        assertTrue(job.isCompleted || job.isActive)
        voice.close()
    }

    // PR #34 round 2 (Opus): a failure after the pipeline is built (here the keyword spotter's native
    // library, which isn't on this JVM) frees the pipeline, and what the caller sees is that failure.
    @Test fun `a hands-free model failing after the pipeline is built closes the pipeline`() {
        val bundle = java.io.File(app.filesDir, CommandSpotter.DIR).apply { mkdirs() }
        java.io.File(bundle, "config.json").writeText("{}")
        java.io.File(bundle, "keywords.json").writeText("""[{"phrase":"send now","tokens":[1,2]}]""")
        val handsFree = VoiceFront(
            app, scope, System::currentTimeMillis,
            object : VoiceFront.Listener {
                override fun onModelsProgress(percent: Int) {}
                override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
                override fun onReady() { ready.incrementAndGet() }
                override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
                override fun onEndOfTurn() {}
                override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
                override fun onInterrupted(reason: String) {}
                override fun onProblem(message: String) {}
            },
            handsFree = true,
            buildPipeline = { _: SpeechConfig -> LoadedPipeline().also { synchronized(pipelines) { pipelines += it } } },
        )
        finishBuilding.countDown()
        val thrown = try { kotlinx.coroutines.runBlocking { handsFree.load("/no/such/models") }; null } catch (e: Error) { e }

        assertTrue("the load failed with an Error (the spotter's library), not quietly: $thrown", thrown != null)
        val pipeline = awaitPipeline()
        assertTrue("the pipeline was closed", pipeline.closed.await(2, TimeUnit.SECONDS))
        assertEquals("closed once", 1, pipeline.closes.get())
        assertEquals("nobody was told it was ready", 0, ready.get())
    }

    // PR #45 round 2 (Hydrogen 2): ending the call while the voice printer loads frees the printer.
    // Its model loads in native code that can't be interrupted, so it finishes after End call.
    @Test fun `ending the call while the voice printer loads closes the printer`() {
        val loading = CountDownLatch(1)
        val finishLoading = CountDownLatch(1)
        val printer = TaggedPrinter()
        val checked = VoiceFront(
            app, scope, System::currentTimeMillis,
            object : VoiceFront.Listener {
                override fun onModelsProgress(percent: Int) {}
                override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
                override fun onReady() { ready.incrementAndGet() }
                override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
                override fun onEndOfTurn() {}
                override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
                override fun onInterrupted(reason: String) {}
                override fun onProblem(message: String) {}
            },
            handsFree = true,
            ownVoice = TaggedPrinter.profile,
            loadPrinter = {
                loading.countDown()
                finishLoading.await(10, TimeUnit.SECONDS)
                printer
            },
            buildPipeline = { _: SpeechConfig -> LoadedPipeline().also { synchronized(pipelines) { pipelines += it } } },
        )
        val job = scope.launch { checked.load("/no/such/models") }
        assertTrue("the printer is loading", loading.await(5, TimeUnit.SECONDS))

        checked.close()
        scope.cancel()
        finishLoading.countDown()

        val deadline = System.currentTimeMillis() + 2_000
        while (!job.isCompleted && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("the load is over", job.isCompleted)
        assertTrue("the printer that finished loading was closed", printer.closed)
        assertTrue("and the pipeline", awaitPipeline().closed.await(2, TimeUnit.SECONDS))
        assertEquals("nobody was told it was ready", 0, ready.get())
    }

    private fun awaitPipeline(): LoadedPipeline {
        val deadline = System.currentTimeMillis() + 2_000
        while (synchronized(pipelines) { pipelines.isEmpty() } && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return synchronized(pipelines) { pipelines.single() }
    }

    private class LoadedPipeline : SpeechPipeline {
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        override val events: SharedFlow<SpeechEvent> = MutableSharedFlow()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun close() {
            closes.incrementAndGet()
            closed.countDown()
        }
        override fun synthesizeStreaming(
            text: String, language: String, voice: String,
            onChunk: (result: audio.soniqo.speech.SpeechSynthesisResult, isFinal: Boolean) -> Unit,
        ) {}
    }
}
