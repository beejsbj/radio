package dev.burooj.cockpitradio.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class MicrophoneOwnershipTest {
    @Test
    fun `only one owner can hold the microphone at a time`() {
        val coord = MicrophoneOwnershipCoordinator()
        val first = coord.tryAcquire(MicOwner.WAKE)
        assertNotNull(first)
        assertEquals(MicOwner.WAKE, coord.owner.value)
        assertNull(coord.tryAcquire(MicOwner.VOICE_CAPTURE))
        assertTrue(coord.release(first!!))
        assertNull(coord.owner.value)
        assertFalse(coord.release(first))

        val second = coord.tryAcquire(MicOwner.VOICE_CAPTURE)
        assertNotNull(second)
        assertEquals(MicOwner.VOICE_CAPTURE, coord.owner.value)
        assertTrue(coord.release(second!!))
    }

    @Test
    fun `active voice session blocks wake acquisition even with no active lease`() {
        val coord = MicrophoneOwnershipCoordinator()
        val session = coord.beginVoiceSession()
        assertTrue(coord.voiceSessionActive.value)
        assertNull(coord.tryAcquire(MicOwner.WAKE))

        val capture = coord.tryAcquire(MicOwner.VOICE_CAPTURE)
        assertNotNull(capture)
        assertTrue(coord.release(capture!!))

        // Still blocked between utterances while the voice session is active.
        assertNull(coord.tryAcquire(MicOwner.WAKE))

        coord.endVoiceSession(session)
        assertFalse(coord.voiceSessionActive.value)
        assertNotNull(coord.tryAcquire(MicOwner.WAKE))
    }

    @Test
    fun `endVoiceSession keeps wake blocked until release job finishes`() {
        val coord = MicrophoneOwnershipCoordinator()
        val session = coord.beginVoiceSession()
        val releaseJob = Job()

        coord.endVoiceSession(session, releaseJob)
        assertTrue(coord.voiceSessionActive.value)
        assertNull(coord.tryAcquire(MicOwner.WAKE))

        releaseJob.complete()
        assertFalse(coord.voiceSessionActive.value)
        assertNotNull(coord.tryAcquire(MicOwner.WAKE))
    }

    @Test
    fun `awaitWakeRelease waits until wake releases its lease`() =
        runTest {
            val coord = MicrophoneOwnershipCoordinator()
            val wake = coord.tryAcquire(MicOwner.WAKE)!!
            val finished = CompletableDeferred<Boolean>()
            val waiter =
                async {
                    coord.awaitWakeRelease()
                    finished.complete(true)
                }
            runCurrent()
            assertFalse(finished.isCompleted)

            coord.release(wake)
            runCurrent()
            assertTrue(finished.await())
            waiter.await()
        }

    private class Counting : AudioCaptureSession {
        var frames = 0
        var closed = false

        override fun read(buffer: ShortArray): Int {
            buffer.fill((++frames).toShort())
            return buffer.size
        }

        override fun capturedAtNanos(frame: Long): Long = frame

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `an offered microphone changes hands with its stored sound, once`() {
        val coord = MicrophoneOwnershipCoordinator()
        val session = Counting()
        repeat(5) { session.read(ShortArray(4)) }
        val warm = WarmMic(checkNotNull(coord.tryAcquire(MicOwner.WAKE)), session, framesRead = 20)
        warm.add(shortArrayOf(5, 5, 5, 5))
        coord.offerWarm(warm)
        assertTrue(warm.read(4))
        assertNull(coord.tryAcquire(MicOwner.VOICE_CAPTURE), "still wake listening's until taken")

        val (lease, taken) = checkNotNull(coord.takeWarm(MicOwner.VOICE_CAPTURE))
        assertFalse(warm.read(4))
        assertFalse(coord.withdrawWarm(warm))
        assertNull(coord.takeWarm(MicOwner.VOICE_CAPTURE))
        val buffer = ShortArray(4)
        assertEquals(listOf(5, 6, 7), (1..3).map { taken.read(buffer).let { buffer[0].toInt() } })
        assertEquals(16, taken.capturedAtNanos(0), "times count from the stored sound")
        assertFalse(coord.release(warm.lease))
        assertTrue(coord.release(lease))
    }

    @Test
    fun `a withdrawn microphone can't be taken`() {
        val coord = MicrophoneOwnershipCoordinator()
        val warm = WarmMic(checkNotNull(coord.tryAcquire(MicOwner.WAKE)), Counting(), framesRead = 0)
        coord.offerWarm(warm)
        assertTrue(coord.withdrawWarm(warm))
        assertNull(coord.takeWarm(MicOwner.VOICE_CAPTURE))
    }

    @Test
    fun `taking an offered microphone waits for one frame at most, however busily it is read`() {
        repeat(5) {
            val coord = MicrophoneOwnershipCoordinator()
            val slow =
                object : AudioCaptureSession {
                    override fun read(buffer: ShortArray): Int {
                        Thread.sleep(32)
                        return buffer.size
                    }

                    override fun close() = Unit
                }
            val warm = WarmMic(checkNotNull(coord.tryAcquire(MicOwner.WAKE)), slow, framesRead = 0)
            coord.offerWarm(warm)
            var readAfter = 0
            val taking = AtomicBoolean()
            val reader =
                thread {
                    val end = System.nanoTime() + 2_000_000_000L
                    while (System.nanoTime() < end) {
                        val before = taking.get()
                        if (!warm.read(512)) break
                        if (before) readAfter++
                    }
                }
            Thread.sleep(100)
            taking.set(true)
            assertNotNull(coord.takeWarm(MicOwner.VOICE_CAPTURE))
            reader.join()
            assertTrue(readAfter <= 1, "read $readAfter more frames first")
        }
    }
}
