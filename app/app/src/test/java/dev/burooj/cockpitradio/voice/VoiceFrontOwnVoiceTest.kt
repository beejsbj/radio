package dev.burooj.cockpitradio.voice

import android.app.Application
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import dev.burooj.cockpitradio.call.OwnVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * T-216: the audio front checks each stretch of a hands-free call against Burooj's voice print and
 * reports the answer with the segment. Without a print it reports segments as before; with a print
 * and no voice model, it fails closed.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontOwnVoiceTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val segments = LinkedBlockingQueue<Pair<String, OwnVoice>>()
    private val started = LinkedBlockingQueue<Long>()
    private val problems = LinkedBlockingQueue<String>()
    private val input = PushedInput()
    private val pipeline = EventPipeline()

    private val listener = object : VoiceFront.Listener {
        override fun onModelsProgress(percent: Int) {}
        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
        override fun onReady() {}
        // Reached only when the front reports a segment without a check.
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {
            segments += transcript to OwnVoice.Unchecked
        }
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String, ownVoice: OwnVoice) {
            segments += transcript to ownVoice
        }
        override fun onEndOfTurn() {}
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
        override fun onInterrupted(reason: String) {}
        override fun onProblem(message: String) { problems += message }
        override fun onSpeechStarted(at: Long) { started += at }
    }

    private fun front(profile: OwnVoiceProfile?, printer: VoicePrinter?) =
        VoiceFront(app, scope, System::currentTimeMillis, listener, handsFree = true, input = input, ownVoice = profile).also {
            assertTrue(it.adopt(pipeline, prints = printer))
            assertTrue(it.openGate())
        }

    @After fun tearDown() = scope.cancel()

    /** One stretch: speech starts, [audio] arrives, the pause, then the transcript. */
    private fun stretch(text: String, audio: FloatArray) = runBlocking {
        withTimeout(5_000) { pipeline.events.subscriptionCount.first { it > 0 } }
        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(audio)
        input.push(TaggedPrinter.silence(0.3))
        pipeline.events.emit(SpeechEvent.SpeechEnded)
        pipeline.events.emit(SpeechEvent.TranscriptionCompleted(text, 1f, 50f))
    }

    private fun next() = segments.poll(5, TimeUnit.SECONDS)

    @Test fun `each stretch is reported with whose voice it is, in order`() {
        val printer = TaggedPrinter()
        front(TaggedPrinter.profile, printer)

        stretch("what's the weather", TaggedPrinter.buroojs(1.5))
        stretch("and now the news", TaggedPrinter.someoneElses(1.5))
        stretch("", TaggedPrinter.someoneElses(0.6))

        assertEquals("what's the weather" to OwnVoice.Burooj, next())
        assertEquals("and now the news" to OwnVoice.SomeoneElse, next())
        assertEquals("a stretch with no words isn't printed; it carries nothing", "" to OwnVoice.Unjudged, next())
        assertEquals(2, printer.printed.size)
    }

    @Test fun `with a print but no voice model, every stretch is unjudged, so it fails closed`() {
        front(TaggedPrinter.profile, printer = null)

        stretch("what's the weather", TaggedPrinter.buroojs(1.5))

        assertEquals("what's the weather" to OwnVoice.Unjudged, next())
    }

    @Test fun `without a print the front reports segments as before, unchecked`() {
        val printer = TaggedPrinter()
        front(profile = null, printer = printer)

        stretch("and now the news", TaggedPrinter.someoneElses(1.5))

        assertEquals("and now the news" to OwnVoice.Unchecked, next())
        assertTrue(printer.printed.isEmpty())
    }

    @Test fun `a voice model that won't load is reported, and gives no printer`() {
        val voice = VoiceFront(app, scope, System::currentTimeMillis, listener, handsFree = true, input = input,
            ownVoice = TaggedPrinter.profile, loadPrinter = { throw IllegalStateException("no model") })

        assertEquals(null, voice.loadVoicePrinter())
        assertTrue(problems.poll(5, TimeUnit.SECONDS)!!.contains("sends nothing"))
    }

    /** Frames pushed by the test, as the microphone would deliver them. */
    private class PushedInput : AudioInput {
        private var onFrame: ((FloatArray, Int) -> Unit)? = null
        override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? {
            this.onFrame = onFrame
            return null
        }
        override fun stop() { onFrame = null }
        fun push(audio: FloatArray) {
            audio.toList().chunked(AudioInput.FRAME).forEach { chunk -> onFrame?.invoke(chunk.toFloatArray(), chunk.size) }
        }
    }

    private class EventPipeline : SpeechPipeline {
        override val events = MutableSharedFlow<SpeechEvent>()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun close() {}
        override fun synthesizeStreaming(
            text: String, language: String, voice: String,
            onChunk: (result: audio.soniqo.speech.SpeechSynthesisResult, isFinal: Boolean) -> Unit,
        ) {}
    }
}
