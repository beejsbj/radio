package dev.burooj.cockpitradio.wake

import audio.soniqo.speech.KeywordDetection
import audio.soniqo.speech.KeywordPhrase
import audio.soniqo.speech.KeywordSpotter
import dev.burooj.cockpitradio.voice.AudioCaptureSession
import dev.burooj.cockpitradio.voice.AudioCaptureSource
import dev.burooj.cockpitradio.voice.MicOwner
import dev.burooj.cockpitradio.voice.MicrophoneOwnershipCoordinator
import dev.burooj.cockpitradio.voice.OwnVoice
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WakeEarTest {
    /** Every frame holds its own number, so a missing or repeated one shows. */
    private class Mic(
        private val refused: Boolean = false,
    ) : AudioCaptureSource,
        AudioCaptureSession {
        var frames = 0
        var closed = false
        val opened = CountDownLatch(1)

        override fun open(
            sampleRate: Int,
            frameSize: Int,
        ): AudioCaptureSession = also { opened.countDown() }

        @Synchronized
        override fun read(buffer: ShortArray): Int {
            if (!refused) Thread.sleep(1)
            frames++
            buffer.fill(if (refused) 0 else frames.toShort())
            return buffer.size
        }

        override fun close() {
            closed = true
        }
    }

    /** Hears "HEY RADIO" at frame [at]; the name ended [agoFrames] before. */
    private class Spotter(
        private val at: Int,
        private val agoFrames: Int,
    ) : KeywordSpotter {
        private var pushed = 0
        var closed = false

        override fun pushAudio(
            samples: FloatArray,
            count: Int,
        ): List<KeywordDetection> {
            if (++pushed != at) return emptyList()
            val now = pushed * FRAME_S
            val last = ((now - agoFrames * FRAME_S - 0.1) / 0.04).toLong()
            return listOf(KeywordDetection("HEY RADIO", intArrayOf(1), longArrayOf(last), last, now))
        }

        override fun endStream(): List<KeywordDetection> = emptyList()

        override fun reset() = Unit

        override fun close() {
            closed = true
        }
    }

    private val coordinator = MicrophoneOwnershipCoordinator()
    private val spelling = WakeSpelling.parse(File("src/main/assets/wake/pieces.txt").readText())
    private val phrases = WakePhrases(WakeSettings.BUILT_IN).spell(spelling)
    private val ends = LinkedBlockingQueue<WakeEar.End>()

    private fun ear(
        mic: Mic,
        spotter: KeywordSpotter,
    ) = WakeEar(coordinator, OwnVoice(), { _: List<KeywordPhrase> -> spotter }, mic)

    @Test
    fun `what follows the name reaches the conversation, whole and in order`() {
        val mic = Mic()
        val spotter = Spotter(at = 40, agoFrames = 6)
        val woken = CountDownLatch(1)
        ear(mic, spotter).start(phrases, { woken.countDown() }, ends::add)
        assertTrue(woken.await(5, TimeUnit.SECONDS))
        // The conversation takes a moment to start.
        Thread.sleep(50)

        val (lease, session) = checkNotNull(coordinator.takeWarm(MicOwner.VOICE_CAPTURE))
        val buffer = ShortArray(512)
        val heard = (1..100).map { session.read(buffer).let { buffer[0].toInt() } }
        assertTrue(heard.first() in 32..36, "starts just after the name, not at ${heard.first()}")
        assertEquals((heard.first() until heard.first() + 100).toList(), heard)

        assertEquals(WakeEar.End.Stopped, ends.poll(5, TimeUnit.SECONDS))
        assertTrue(spotter.closed)
        assertFalse(mic.closed, "the conversation has it now")
        assertEquals(MicOwner.VOICE_CAPTURE, coordinator.owner.value)
        assertTrue(coordinator.release(lease))
    }

    @Test
    fun `stopping lets go of the microphone`() {
        val mic = Mic()
        val ear = ear(mic, Spotter(at = -1, agoFrames = 0))
        ear.start(phrases, {}, ends::add)
        assertTrue(mic.opened.await(5, TimeUnit.SECONDS))
        ear.stop()
        assertEquals(WakeEar.End.Stopped, ends.poll(5, TimeUnit.SECONDS))
        assertTrue(mic.closed)
        assertNotNull(coordinator.tryAcquire(MicOwner.VOICE_CAPTURE))
    }

    @Test
    fun `a conversation started by hand takes the microphone from wake listening`() {
        val mic = Mic()
        ear(mic, Spotter(at = -1, agoFrames = 0)).start(phrases, {}, ends::add)
        assertTrue(mic.opened.await(5, TimeUnit.SECONDS))
        coordinator.beginVoiceSession()
        assertEquals(WakeEar.End.Stopped, ends.poll(5, TimeUnit.SECONDS))
        assertNotNull(coordinator.tryAcquire(MicOwner.VOICE_CAPTURE))
    }

    @Test
    fun `a microphone Android has muted counts as failed, not as quiet`() {
        val mic = Mic(refused = true)
        val hears = CountDownLatch(1)
        ear(mic, Spotter(at = -1, agoFrames = 0)).start(phrases, {}, ends::add, hears::countDown)
        assertTrue(ends.poll(5, TimeUnit.SECONDS) is WakeEar.End.Failed)
        assertEquals(1L, hears.count, "it never heard anything")
        assertTrue(mic.closed)
        assertNotNull(coordinator.tryAcquire(MicOwner.WAKE))
    }

    @Test
    fun `turned off just after a name, it lets go of the microphone at once`() {
        val mic = Mic()
        val woken = CountDownLatch(1)
        val ear = ear(mic, Spotter(at = 3, agoFrames = 0))
        ear.start(phrases, { woken.countDown() }, ends::add)
        assertTrue(woken.await(5, TimeUnit.SECONDS))
        ear.stop()
        assertNull(ends.poll(100, TimeUnit.MILLISECONDS), "a conversation may still be starting")
        ear.cancel()
        assertEquals(WakeEar.End.Stopped, ends.poll(5, TimeUnit.SECONDS))
        assertTrue(mic.closed)
        assertNull(coordinator.takeWarm(MicOwner.VOICE_CAPTURE))
    }

    private companion object {
        const val FRAME_S = 512 / 16_000.0
    }

    @Test
    fun `it says so once it really hears the room`() {
        val ear = ear(Mic(), Spotter(at = -1, agoFrames = 0))
        val hears = CountDownLatch(1)
        ear.start(phrases, {}, ends::add, hears::countDown)
        assertTrue(hears.await(5, TimeUnit.SECONDS))
        ear.stop()
    }
}
