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
}
