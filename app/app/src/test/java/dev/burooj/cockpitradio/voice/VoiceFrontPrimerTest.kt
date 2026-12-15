package dev.burooj.cockpitradio.voice

import android.app.Application
import android.media.AudioManager
import android.os.Looper
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import audio.soniqo.speech.SpeechSynthesisResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * T-231, Hydrogen's review of PR #8: a reply's primer plays silence until its first audio. When the
 * reply is stopped first (barge-in, End call, another app taking the audio, a phone call), the
 * native renderer can take a while to return. The primer must stop at once, not when the renderer
 * gets round to returning; and a render that fails must stop it too.
 *
 * The pipeline here starts rendering, then ignores cancellation until the test lets it go, as a
 * slow native call would; or hands back one chunk and returns.
 *
 * Sonnet's review of PR #8 asked for the wiring too: a reply must start a primer, and stop it when
 * its first audio goes to the speaker.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontPrimerTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val audio = app.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipeline = SlowPipeline()
    private val primers = CopyOnWriteArrayList<FakePrimer>()
    private val voice = VoiceFront(app, scope, System::currentTimeMillis, NoListener) {
        FakePrimer().also { primers += it }
    }

    @After fun letGo() {
        pipeline.letGo()
        scope.cancel()
    }

    @Test fun `a reply plays silence until its first audio, and stops it there`() {
        pipeline.oneChunk = true
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "Hello there, this is a reply.", "")
        assertTrue("the reply rendered", pipeline.rendered.await(2, TimeUnit.SECONDS))
        assertEquals("one primer for the reply", 1, primers.size)
        assertEquals(
            "the primer was still playing when the first audio went to the speaker",
            true,
            pipeline.primerStoppedByFirstChunk,
        )
    }

    @Test fun `a call that doesn't prime starts no primer`() {
        voice.tuning = SpeechTuning(primeOutput = false)
        pipeline.oneChunk = true
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "Hello there, this is a reply.", "")
        assertTrue("the reply rendered", pipeline.rendered.await(2, TimeUnit.SECONDS))
        assertEquals("no primer", 0, primers.size)
    }

    @Test fun `stopping a reply stops its primer while the renderer is still returning`() {
        val primer = replyRendering()
        voice.stopPlayback()
        assertStopsAtOnce(primer, "the reply is stopped")
    }

    @Test fun `ending the call stops the primer while the renderer is still returning`() {
        val primer = replyRendering()
        voice.close()
        assertStopsAtOnce(primer, "the call ends")
    }

    @Test fun `losing audio focus stops the primer while the renderer is still returning`() {
        val primer = replyRendering()
        shadowOf(audio).lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertStopsAtOnce(primer, "another app takes the audio")
    }

    @Test fun `a phone call stops the primer while the renderer is still returning`() {
        val primer = replyRendering()
        audio.mode = AudioManager.MODE_IN_CALL
        shadowOf(Looper.getMainLooper()).idle()
        assertStopsAtOnce(primer, "a phone call starts")
    }

    // T-213's hands-free calls keep the gate open while a reply is awaited or plays. The primer
    // writes digital silence, so the microphone hears nothing of it; what matters is that an
    // interruption still stops it at once and still reaches the engine, which shuts the gate.
    @Test fun `in a hands-free call, losing audio focus stops the primer and reports the interruption`() {
        val heard = RecordingListener()
        val handsFree = VoiceFront(app, scope, System::currentTimeMillis, heard, handsFree = true, input = SilentInput()) {
            FakePrimer().also { primers += it }
        }
        assertTrue(handsFree.adopt(pipeline))
        assertTrue("the hands-free gate opens", handsFree.openGate())
        handsFree.speak("u1", "Hello there, this is a reply.", "")
        assertTrue("the reply reaches the renderer", pipeline.rendering.await(2, TimeUnit.SECONDS))
        val primer = awaitPrimer()

        shadowOf(audio).lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertStopsAtOnce(primer, "another app takes the audio in a hands-free call")
        assertTrue("the engine hears of the interruption, to shut the gate", heard.interrupted.await(1, TimeUnit.SECONDS))
        handsFree.close()
    }

    // T-345 item 4 (Opus on #35): a navigation prompt asks to play over the call, allowing it to duck. A card's reading
    // must be heard whole, so it is stopped and reported stopped (the call reads it again); a reply ducks and plays on.
    @Test fun `a card's reading ducked under another app is stopped, and reported stopped, without shutting the gate`() {
        val heard = RecordingListener()
        val front = VoiceFront(app, scope, System::currentTimeMillis, heard) { FakePrimer().also { primers += it } }
        assertTrue(front.adopt(pipeline))
        front.speak("r1", "Otto wants to add 'buy cat food' to tududi. Yes or no?", "", cutIfDucked = true)
        assertTrue("the reading reaches the renderer", pipeline.rendering.await(2, TimeUnit.SECONDS))
        val primer = awaitPrimer()

        shadowOf(audio).lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertStopsAtOnce(primer, "a navigation prompt ducks the reading")
        assertEquals(listOf("r1"), heard.stopped)
        assertEquals("not an interruption", 1L, heard.interrupted.count)
        front.close()
    }

    @Test fun `a reply ducked under another app plays on`() {
        val heard = RecordingListener()
        val front = VoiceFront(app, scope, System::currentTimeMillis, heard) { FakePrimer().also { primers += it } }
        assertTrue(front.adopt(pipeline))
        front.speak("u1", "It's eighteen degrees and sunny in Lisbon.", "")
        assertTrue("the reply reaches the renderer", pipeline.rendering.await(2, TimeUnit.SECONDS))
        val primer = awaitPrimer()

        shadowOf(audio).lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertFalse("the reply goes on under the prompt", primer.closed.await(300, TimeUnit.MILLISECONDS))
        assertEquals(emptyList<String>(), heard.stopped)
        front.close()
    }

    @Test fun `a render that fails stops the primer`() {
        pipeline.failure = RuntimeException("render failed")
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "Hello there, this is a reply.", "")
        val primer = awaitPrimer()
        assertTrue("the primer stops when the render fails", primer.closed.await(2, TimeUnit.SECONDS))
        assertEquals("closed once", 1, primer.closes)
    }

    /** Speak a reply and wait until it is inside the renderer, with its primer playing. */
    private fun replyRendering(): FakePrimer {
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "Hello there, this is a reply.", "")
        assertTrue("the reply reaches the renderer", pipeline.rendering.await(2, TimeUnit.SECONDS))
        val primer = awaitPrimer()
        assertEquals("the primer plays while the reply renders", 0, primer.closes)
        return primer
    }

    private fun awaitPrimer(): FakePrimer {
        val deadline = System.currentTimeMillis() + 2_000
        while (primers.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertEquals("one primer for the reply", 1, primers.size)
        return primers.single()
    }

    private fun assertStopsAtOnce(primer: FakePrimer, path: String) {
        assertTrue(
            "the primer keeps playing silence after $path, until the renderer returns",
            primer.closed.await(500, TimeUnit.MILLISECONDS),
        )
        assertTrue("the renderer is still returning", pipeline.stillRendering)
    }

    private class FakePrimer : AutoCloseable {
        val closed = CountDownLatch(1)
        @Volatile var closes = 0

        @Synchronized override fun close() {
            closes++
            closed.countDown()
        }
    }

    /**
     * Renders until [letGo], whatever cancelSynthesis says; or throws [failure]; or, with
     * [oneChunk], hands back one chunk and returns.
     */
    private inner class SlowPipeline : SpeechPipeline {
        val rendering = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        @Volatile var oneChunk = false
        /** Whether the reply's primer was stopped by the time its first chunk had been handed over. */
        @Volatile var primerStoppedByFirstChunk: Boolean? = null
        private val released = CountDownLatch(1)
        @Volatile var failure: Exception? = null
        @Volatile var stillRendering = false

        fun letGo() = released.countDown()

        override val events: SharedFlow<SpeechEvent> = MutableSharedFlow()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun close() {}

        override fun synthesizeStreaming(
            text: String,
            language: String,
            voice: String,
            onChunk: (result: SpeechSynthesisResult, isFinal: Boolean) -> Unit,
        ) {
            failure?.let { throw it }
            if (oneChunk) {
                onChunk(SpeechSynthesisResult(sampleRate = 24_000, pcm16 = ByteArray(960)), true)
                primerStoppedByFirstChunk = primers.singleOrNull()?.let { it.closes > 0 }
                rendered.countDown()
                return
            }
            stillRendering = true
            rendering.countDown()
            try {
                released.await(10, TimeUnit.SECONDS)
            } finally {
                stillRendering = false
            }
        }
    }

    /** Stands in for the microphone in a hands-free call: starts, delivers nothing. */
    private class SilentInput : AudioInput {
        override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? = null
        override fun stop() {}
    }

    private class RecordingListener : VoiceFront.Listener {
        val interrupted = CountDownLatch(1)
        override fun onModelsProgress(percent: Int) {}
        override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
        override fun onReady() {}
        override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
        override fun onEndOfTurn() {}
        /** Replies reported stopped short (not started, not finished), by id. */
        val stopped = CopyOnWriteArrayList<String>()
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {
            if (!started && !finished) stopped += utteranceId
        }
        override fun onInterrupted(reason: String) = interrupted.countDown()
        override fun onProblem(message: String) {}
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
