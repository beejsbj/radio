package dev.burooj.cockpitradio.voice

import android.app.Application
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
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
 * T-262, PR #47 review (Haiku 3): a pause now leaves the recogniser loaded instead of freeing it, so what it had
 * half-heard at the moment the microphone went off must not carry into the next recording. Closing the microphone
 * for a pause (as the voice-message runtime does) drops the turn in flight; the models stay.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontPauseTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipeline = RecordingPipeline()
    private val front = VoiceFront(app, scope, System::currentTimeMillis, NoListener, handsFree = true, input = SilentInput())

    @After fun tearDown() = scope.cancel()

    @Test fun `closing the microphone for a pause drops the turn in flight and keeps the pipeline loaded`() {
        assertTrue(front.adopt(pipeline))
        assertTrue("the microphone opens", front.openGate())

        front.closeGate(dropTurn = true)

        assertTrue("the half-heard turn is dropped", pipeline.turnDropped.await(2, TimeUnit.SECONDS))
        assertEquals("only once", 1, pipeline.drops.get())
        assertEquals("the pipeline is not closed: the models stay loaded", 0, pipeline.closes.get())
    }

    @Test fun `closing the microphone with the gate already shut still drops the turn`() {
        assertTrue(front.adopt(pipeline))

        front.closeGate(dropTurn = true)

        assertTrue("dropped", pipeline.turnDropped.await(2, TimeUnit.SECONDS))
        assertEquals(0, pipeline.closes.get())
    }

    @Test fun `a call's gate closing (no pause) does not drop the turn`() {
        assertTrue(front.adopt(pipeline))
        assertTrue(front.openGate())

        front.closeGate()
        Thread.sleep(300)

        assertEquals("the call engine ends its own turns", 0, pipeline.drops.get())
    }

    private class SilentInput : AudioInput {
        override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? = null
        override fun stop() {}
    }

    private class RecordingPipeline : SpeechPipeline {
        val turnDropped = CountDownLatch(1)
        val drops = AtomicInteger()
        val closes = AtomicInteger()
        override val events: SharedFlow<SpeechEvent> = MutableSharedFlow()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun cancelCurrentTurn() { drops.incrementAndGet(); turnDropped.countDown() }
        override fun close() { closes.incrementAndGet() }
    }

    private object NoListener : VoiceFront.Listener {
        override fun onModelsProgress(percent: Int) {}
        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
        override fun onReady() {}
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
        override fun onEndOfTurn() {}
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
        override fun onInterrupted(reason: String) {}
        override fun onProblem(message: String) {}
    }
}
