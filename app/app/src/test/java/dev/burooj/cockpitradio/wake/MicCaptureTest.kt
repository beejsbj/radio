package dev.burooj.cockpitradio.wake

import dev.burooj.cockpitradio.call.WakeTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PR #37 round 2: the wake loop gives the microphone back however it ends. A read error or a spotter
 * failure used to leave the AudioRecord recording, and nothing said wake listening had stopped.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class MicCaptureTest {
    private class FakeRecorder(private val reads: List<Int>) : MicCapture.Recorder {
        val released = CountDownLatch(1)
        val stops = AtomicInteger()
        private var next = 0
        override fun start() = Unit
        override fun read(frame: FloatArray): Int {
            if (next >= reads.size) { Thread.sleep(5); return frame.size }
            return reads[next++]
        }
        override fun stop() { stops.incrementAndGet() }
        override fun release() { released.countDown() }
    }

    private class Quiet : MicCapture.Spotting {
        override fun push(samples: FloatArray, count: Int): List<WakeTarget> = emptyList()
        override fun reset() = Unit
    }

    private fun capture(recorder: MicCapture.Recorder, spotter: MicCapture.Spotting, stopped: MutableList<MicCapture>, latch: CountDownLatch, onHit: (WakeTarget) -> Unit = {}): MicCapture {
        lateinit var made: MicCapture
        made = MicCapture(recorder, spotter, { _, target -> onHit(target) }, onStopped = { stopped += it; latch.countDown() })
        return made.also { it.begin() }
    }

    @Test
    fun `a microphone read error releases the recorder and tells the listener it stopped`() {
        val recorder = FakeRecorder(listOf(512, 512, -3))
        val stopped = mutableListOf<MicCapture>()
        val told = CountDownLatch(1)

        val made = capture(recorder, Quiet(), stopped, told)

        assertTrue("the listener was told", told.await(5, TimeUnit.SECONDS))
        assertTrue("the recorder was released", recorder.released.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(made), stopped)
    }

    @Test
    fun `a keyword spotter that throws releases the recorder and tells the listener it stopped`() {
        val recorder = FakeRecorder(emptyList())
        val broken = object : MicCapture.Spotting {
            override fun push(samples: FloatArray, count: Int): List<WakeTarget> = throw IllegalStateException("the model broke")
            override fun reset() = Unit
        }
        val stopped = mutableListOf<MicCapture>()
        val told = CountDownLatch(1)

        capture(recorder, broken, stopped, told)

        assertTrue(told.await(5, TimeUnit.SECONDS))
        assertTrue("the recorder was released", recorder.released.await(5, TimeUnit.SECONDS))
        assertEquals(1, stopped.size)
    }

    @Test
    fun `closing it releases the recorder once, and a stop the listener asked for is not reported as a failure`() {
        val recorder = FakeRecorder(emptyList())
        val stopped = mutableListOf<MicCapture>()
        val made = capture(recorder, Quiet(), stopped, CountDownLatch(1))

        made.close()
        made.close()

        assertTrue(recorder.released.await(5, TimeUnit.SECONDS))
        assertEquals("not reported: the listener closed it", emptyList<MicCapture>(), stopped)
        assertFalse("stopped once", recorder.stops.get() > 1)
    }

    // T-293 part 3 (#25 reviews): the listener takes a hit only from the capture it holds, so the capture must name
    // itself; were it to pass anything else, every wake phrase would be dropped without a word.
    @Test
    fun `a hit names the capture that heard it`() {
        val target = WakeTarget("otto", "Otto")
        val spotter = object : MicCapture.Spotting {
            var heard = false
            override fun push(samples: FloatArray, count: Int) = if (heard) emptyList() else listOf(target).also { heard = true }
            override fun reset() = Unit
        }
        val hits = mutableListOf<Pair<MicCapture, WakeTarget>>()
        val got = CountDownLatch(1)
        val made = MicCapture(FakeRecorder(emptyList()), spotter, { from, t -> hits += from to t; got.countDown() }, onStopped = {})

        made.begin()
        assertTrue(got.await(5, TimeUnit.SECONDS))
        made.close()

        assertTrue("the hit came from this capture", hits.single().first === made)
        assertEquals(target, hits.single().second)
    }
}
