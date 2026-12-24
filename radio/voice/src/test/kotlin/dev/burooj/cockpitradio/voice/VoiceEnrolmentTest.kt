package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.voice.VoiceEnrolment.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceEnrolmentTest {
    @TempDir
    lateinit var dir: File

    private val microphone = MicrophoneOwnershipCoordinator()

    private class Source(
        var left: Long = 0,
        val metered: Boolean = false,
        val print: (Int) -> FloatArray = { floatArrayOf(1f, 0f) },
    ) : VoicePrintSource {
        var fetched = 0

        override fun missing() = left to metered

        override suspend fun fetch(onPercent: (Int) -> Unit) {
            fetched++
            left = 0
        }

        override fun open() =
            object : VoicePrinter {
                private var n = 0

                override fun print(speech: FloatArray) = print(n++)
            }
    }

    /** Speech, or a silent room. */
    private class Mic(
        val loudness: Int,
    ) : AudioCaptureSource,
        AudioCaptureSession {
        private val random = Random(1)
        var frames = 0
        var closed = false

        override fun open(
            sampleRate: Int,
            frameSize: Int,
        ) = this

        override fun read(buffer: ShortArray): Int {
            frames++
            for (i in buffer.indices) buffer[i] = random.nextInt(-loudness, loudness + 1).toShort()
            return buffer.size
        }

        override fun close() {
            closed = true
        }
    }

    private fun TestScope.enrolment(
        source: Source,
        mic: Mic,
        his: HisVoice,
    ) = VoiceEnrolment(his, source, backgroundScope, microphone, mic, UnconfinedTestDispatcher(testScheduler))

    private fun his() = HisVoice(File(dir, "his-voice"))

    @Test
    fun `it listens until it has heard enough, and gives the microphone back`() =
        runTest {
            val his = his()
            val mic = Mic(3_000)
            val enrolment = enrolment(Source(left = 5), mic, his)
            enrolment.begin()
            assertEquals(Step.Idle, enrolment.step.value)
            assertTrue(his.known.value)
            assertTrue(mic.frames * 512 / 16_000 in 14..17, "${mic.frames} frames")
            assertTrue(mic.closed)
            assertFalse(microphone.voiceSessionActive.value)
            assertNotNull(microphone.tryAcquire(MicOwner.WAKE))
        }

    @Test
    fun `it asks before a download off Wi-Fi`() =
        runTest {
            val source = Source(left = 29_600_000, metered = true)
            val his = his()
            val enrolment = enrolment(source, Mic(3_000), his)
            enrolment.begin()
            assertEquals(Step.AskDownload(30), enrolment.step.value)
            assertEquals(0, source.fetched)
            enrolment.begin(allowMetered = true)
            assertTrue(his.known.value)
        }

    @Test
    fun `silence, two people or a busy microphone teach it nothing`() =
        runTest {
            val his = his()
            val silent = enrolment(Source(), Mic(0), his)
            silent.begin()
            assertTrue(silent.step.value is Step.Failed)

            val two = enrolment(Source(print = { if (it % 2 == 0) floatArrayOf(1f, 0f) else floatArrayOf(-0.2f, 1f) }), Mic(3_000), his)
            two.begin()
            assertTrue(two.step.value is Step.Failed)

            microphone.tryAcquire(MicOwner.VOICE_CAPTURE)
            val busy = enrolment(Source(), Mic(3_000), his)
            busy.begin()
            assertTrue(busy.step.value is Step.Failed)
            assertFalse(his.known.value)
        }
}
