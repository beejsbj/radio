package dev.burooj.cockpitradio.voice

import android.app.Application
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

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
    private val input = SilentInput()
    private val front = VoiceFront(app, scope, System::currentTimeMillis, NoListener, handsFree = true, input = input)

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

    @Test fun `a phone hold cannot be acknowledged inside the platform start`() {
        val permit = CapturePermit()
        val holding = CountDownLatch(1)
        val acknowledged = CountDownLatch(1)
        assertTrue(permit.start {
            thread {
                holding.countDown()
                permit.hold()
                acknowledged.countDown()
            }
            assertTrue(holding.await(2, TimeUnit.SECONDS))
            assertFalse("hold crossed start", acknowledged.await(250, TimeUnit.MILLISECONDS))
        })
        assertTrue(acknowledged.await(2, TimeUnit.SECONDS))
        assertFalse(permit.start { error("started after hold") })
    }

    @Test fun `an old frame cannot cross into the next recording`() {
        assertTrue(front.adopt(pipeline))
        val permit = CapturePermit()
        assertTrue(front.openGate(permit))
        val prior = input.frame
        val inside = CountDownLatch(1)
        val drain = CountDownLatch(1)
        pipeline.beforePush = { inside.countDown(); drain.await(3, TimeUnit.SECONDS) }
        val reader = thread { prior(floatArrayOf(1f), 1) }
        assertTrue(inside.await(2, TimeUnit.SECONDS))
        permit.hold()
        val switching = CountDownLatch(1)
        val reopened = CountDownLatch(1)
        val next = thread {
            switching.countDown()
            front.closeGate()
            if (front.openGate()) reopened.countDown()
        }
        try {
            assertTrue(switching.await(2, TimeUnit.SECONDS))
            assertFalse("old frame outlived its gate", reopened.await(250, TimeUnit.MILLISECONDS))
        } finally {
            drain.countDown()
            reader.join(2_000)
            next.join(2_000)
        }
        assertEquals(0L, reopened.count)
        prior(floatArrayOf(2f), 1)
        input.frame(floatArrayOf(3f), 1)
        assertEquals(listOf(1f, 3f), pipeline.audio)
    }

    // T-281 (PR #47 review, Haiku M3): the microphone of a pause takes a moment to stop; if the screen comes back and the
    // gate opens in that moment, the new microphone is already feeding the recogniser, so the drop must not happen.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a gate that opens again before the old microphone has stopped keeps the new turn`() = runTest {
        val stopping = CompletableDeferred<Unit>()
        val input = SlowToStopInput(stopping)
        val front = VoiceFront(app, scope, System::currentTimeMillis, NoListener, handsFree = true,
            input = input, cleanup = this)
        assertTrue(front.adopt(pipeline))
        assertTrue(front.openGate())

        front.closeGate(dropTurn = true)
        runCurrent()
        assertTrue("open again while the old microphone is still stopping", front.openGate())
        stopping.complete(Unit)
        runCurrent()

        assertEquals("the recogniser is hearing the new turn: nothing is dropped", 0, pipeline.drops.get())
        assertTrue(front.isListening)
    }

    // T-281: the gate check and the drop share the write lock. A gate that opens while the drop is running waits for it,
    // so the drop can't take the first audio of the new turn with it.
    @Test fun `a gate that opens during the drop waits for it`() {
        val blocking = BlockingDropPipeline()
        val front = VoiceFront(app, scope, System::currentTimeMillis, NoListener, handsFree = true,
            input = SilentInput(), cleanup = scope)
        assertTrue(front.adopt(blocking))
        assertTrue(front.openGate())
        front.closeGate(dropTurn = true)

        val opened = AtomicBoolean(false)
        val reopen = Thread { opened.set(front.openGate()) }.apply { isDaemon = true }
        try {
            assertTrue("the drop started", blocking.dropping.await(5, TimeUnit.SECONDS))
            reopen.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (reopen.isAlive && !parkedOnTheLock(reopen) && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
            }
            assertTrue("the gate waits for the drop", parkedOnTheLock(reopen))
            assertFalse("the gate is still shut", front.isListening)
        } finally {
            blocking.finish.countDown()
            reopen.join(5_000)
        }
        assertTrue("open once the drop is done", opened.get() && front.isListening)
        assertEquals(1, blocking.drops.get())
    }

    private fun parkedOnTheLock(t: Thread): Boolean =
        LockSupport.getBlocker(t)?.javaClass?.name?.startsWith("java.util.concurrent.locks.ReentrantReadWriteLock") == true

    /** An input that reports its loop stopped only when [stopped] completes. */
    private class SlowToStopInput(private val stopped: CompletableDeferred<Unit>) : AudioInput {
        override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? = null
        override fun stop() {}
        override suspend fun awaitStopped() = stopped.await()
    }

    /** A pipeline whose drop runs until [finish] is counted down. */
    private class BlockingDropPipeline : SpeechPipeline {
        val dropping = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val drops = AtomicInteger()
        override val events: SharedFlow<SpeechEvent> = MutableSharedFlow()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun cancelCurrentTurn() {
            drops.incrementAndGet()
            dropping.countDown()
            finish.await()
        }
        override fun close() {}
    }

    private class SilentInput : AudioInput {
        lateinit var frame: (FloatArray, Int) -> Unit
        override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? {
            frame = onFrame
            return null
        }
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
        val audio = mutableListOf<Float>()
        var beforePush: () -> Unit = {}
        override fun pushAudio(samples: FloatArray) {
            beforePush()
            audio.addAll(samples.toList())
        }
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
