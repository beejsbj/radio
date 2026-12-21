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
import kotlinx.coroutines.delay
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
    private val spans = LinkedBlockingQueue<Triple<String, Long, Long>>()
    /** The call's clock, moved by the test. */
    private val clock = java.util.concurrent.atomic.AtomicLong(100_000)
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
            spans += Triple(transcript, startedAt, endedAt)
            segments += transcript to ownVoice
        }
        override fun onEndOfTurn() {}
        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
        override fun onInterrupted(reason: String) {}
        override fun onProblem(message: String) { problems += message }
        override fun onSpeechStarted(at: Long) { started += at }
    }

    private fun front(profile: OwnVoiceProfile?, printer: VoicePrinter?) =
        VoiceFront(app, scope, clock::get, listener, handsFree = true, input = input, ownVoice = profile).also {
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

    // PR #45 round 2 (Hydrogen 1, Sonnet F3): a stretch can start before the last one's transcript
    // is in. Each transcript is judged on its own stretch's audio.
    @Test fun `a stretch that starts before the last transcript is in doesn't take its audio`() = runBlocking {
        val printer = TaggedPrinter()
        front(TaggedPrinter.profile, printer)
        withTimeout(5_000) { pipeline.events.subscriptionCount.first { it > 0 } }

        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(TaggedPrinter.buroojs(1.5))
        input.push(TaggedPrinter.silence(0.3))
        pipeline.events.emit(SpeechEvent.SpeechEnded)
        // The TV starts before Burooj's transcript is in.
        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(TaggedPrinter.someoneElses(1.5))
        pipeline.events.emit(SpeechEvent.TranscriptionCompleted("what's the weather", 1f, 50f))
        input.push(TaggedPrinter.silence(0.3))
        pipeline.events.emit(SpeechEvent.SpeechEnded)
        pipeline.events.emit(SpeechEvent.TranscriptionCompleted("and now the news", 1f, 50f))

        assertEquals("what's the weather" to OwnVoice.Burooj, next())
        assertEquals("and now the news" to OwnVoice.SomeoneElse, next())
    }

    @Test fun `both stretches ended before either transcript is in`() = runBlocking {
        val printer = TaggedPrinter()
        front(TaggedPrinter.profile, printer)
        withTimeout(5_000) { pipeline.events.subscriptionCount.first { it > 0 } }

        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(TaggedPrinter.someoneElses(1.5))
        input.push(TaggedPrinter.silence(0.3))
        pipeline.events.emit(SpeechEvent.SpeechEnded)
        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(TaggedPrinter.buroojs(1.5))
        input.push(TaggedPrinter.silence(0.3))
        pipeline.events.emit(SpeechEvent.SpeechEnded)
        pipeline.events.emit(SpeechEvent.TranscriptionCompleted("and now the news", 1f, 50f))
        pipeline.events.emit(SpeechEvent.TranscriptionCompleted("what's the weather", 1f, 50f))

        assertEquals("and now the news" to OwnVoice.SomeoneElse, next())
        assertEquals("what's the weather" to OwnVoice.Burooj, next())
    }

    @Test fun `a transcript with no stretch of its own is unjudged`() = runBlocking {
        val printer = TaggedPrinter()
        front(TaggedPrinter.profile, printer)
        withTimeout(5_000) { pipeline.events.subscriptionCount.first { it > 0 } }

        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(TaggedPrinter.buroojs(1.5))
        // Still talking: no pause yet, so no stretch has ended for this transcript to be about.
        pipeline.events.emit(SpeechEvent.TranscriptionCompleted("what's the weather", 1f, 50f))

        assertEquals("what's the weather" to OwnVoice.Unjudged, next())
    }

    // PR #45 round 2 (Sonnet F2): the recogniser's pipeline sets no cap on a stretch's length, so a
    // stretch can run past the thirty seconds kept for the check. What wasn't kept wasn't checked.
    @Test fun `a stretch longer than the audio kept for it is unjudged`() {
        val printer = TaggedPrinter()
        front(TaggedPrinter.profile, printer)

        stretch("and then I said", TaggedPrinter.buroojs(31.0))

        assertEquals("and then I said" to OwnVoice.Unjudged, next())
    }

    // PR #45 round 3. Stretches and transcripts are paired by their order: the recogniser's events
    // carry no index. However that pairing slips, a transcript must never be judged on another
    // stretch's audio and pass.

    private suspend fun ready() = withTimeout(5_000) { pipeline.events.subscriptionCount.first { it > 0 } }

    /** Speech starts, [audio] and the pause arrive, the detector hears the pause; no transcript yet. */
    private suspend fun spoken(audio: FloatArray) {
        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        clock.addAndGet(audio.size / 16L)
        input.push(audio)
        input.push(TaggedPrinter.silence(0.3))
        clock.addAndGet(300)
        pipeline.events.emit(SpeechEvent.SpeechEnded)
    }

    private suspend fun transcript(text: String) = pipeline.events.emit(SpeechEvent.TranscriptionCompleted(text, 1f, 50f))

    // Sonnet F2: a stretch that never gets its transcript.
    @Test fun `a stretch whose transcript never comes doesn't lend its audio to the next`() = runBlocking {
        front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        spoken(TaggedPrinter.buroojs(1.5)) // its transcript never comes
        spoken(TaggedPrinter.someoneElses(1.5))
        transcript("and now the news")

        val (_, voice) = next()!!
        assertTrue("the TV's words are not passed as Burooj's: $voice", voice != OwnVoice.Burooj)
    }

    @Test fun `past the limit, a stretch left without its transcript no longer counts`() = runBlocking {
        front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        spoken(TaggedPrinter.buroojs(1.5)) // its transcript never comes
        spoken(TaggedPrinter.someoneElses(1.5))
        transcript("and now the news")
        next()
        clock.addAndGet(StretchAudio.STALE_MS + 1_000)
        spoken(TaggedPrinter.buroojs(1.5))
        transcript("what's the weather")

        assertEquals("what's the weather" to OwnVoice.Burooj, next())
    }

    // Hydrogen 1: the gate shuts and opens again with a stretch left without its transcript.
    @Test fun `after the gate opens again, a stretch from before it never puts the TV on Burooj's audio`() = runBlocking {
        val voice = front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        spoken(TaggedPrinter.buroojs(1.5)) // its transcript never comes
        voice.closeGate()
        assertTrue(voice.openGate())
        spoken(TaggedPrinter.buroojs(1.5))
        spoken(TaggedPrinter.someoneElses(1.5))
        transcript("what's the weather")
        transcript("and now the news")

        next()
        val (_, second) = next()!!
        assertTrue("the TV's words are not passed as Burooj's: $second", second != OwnVoice.Burooj)
    }

    // Hydrogen 2: a transcript while its stretch is still open, after an earlier stretch.
    @Test fun `a transcript for a stretch still open is reported with a span that runs forwards`() = runBlocking {
        front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        spoken(TaggedPrinter.buroojs(1.5))
        transcript("what's the weather")
        spans.poll(5, TimeUnit.SECONDS)!!
        clock.addAndGet(1_000)
        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        clock.addAndGet(800)
        input.push(TaggedPrinter.someoneElses(0.8))
        transcript("send now")

        val (_, from, to) = spans.poll(5, TimeUnit.SECONDS)!!
        assertTrue("started $from, ended $to", from <= to)
    }

    // Hydrogen 1: every way the microphone stops lets go of the audio held for the check.
    @Test fun `when the gate shuts, the audio held for the check is let go`() = runBlocking {
        val voice = front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        spoken(TaggedPrinter.buroojs(1.5)) // waiting for its transcript
        pipeline.events.emit(SpeechEvent.SpeechStarted)
        started.poll(5, TimeUnit.SECONDS)!!
        input.push(TaggedPrinter.buroojs(0.5)) // still being said
        assertEquals(2, voice.stretch.audioHeld())

        voice.closeGate()

        assertEquals(0, voice.stretch.audioHeld())
    }

    @Test fun `when the call ends, the audio held for the check is let go`() = runBlocking {
        val voice = front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        spoken(TaggedPrinter.buroojs(1.5))
        assertEquals(1, voice.stretch.audioHeld())

        voice.close()

        assertEquals(0, voice.stretch.audioHeld())
    }

    // Sonnet F3: too long to check is said, not silent.
    @Test fun `a stretch too long to check says so`() {
        front(TaggedPrinter.profile, TaggedPrinter())

        stretch("and then I said", TaggedPrinter.buroojs(31.0))

        assertEquals(OwnVoice.Unjudged, next()!!.second)
        val problem = problems.poll(5, TimeUnit.SECONDS)
        assertTrue("told: $problem", problem != null && problem.contains("too long"))
    }

    // T-283 item 2 (Sonnet 4): "too long" is for Burooj's long stretch. A TV running for thirty seconds is dropped
    // like any other voice, and must not put a message on his screen.
    @Test fun `another voice's stretch that is too long is dropped without the too-long message`() {
        front(TaggedPrinter.profile, TaggedPrinter())

        stretch("and now the news", TaggedPrinter.someoneElses(31.0))

        assertTrue("dropped, not passed as his", next()!!.second != OwnVoice.Burooj)
        assertEquals("no message on his screen", null, problems.poll(300, TimeUnit.MILLISECONDS))
    }

    // T-283 round 2 (Opus 3): the check on a too-long stretch only decides whether the message shows, so it prints the
    // first window and stops. Five prints ahead of Burooj's next line would be 5 windows of the turn model's thread.
    @Test fun `a stretch too long to check is printed once, not window by window`() {
        val printer = TaggedPrinter()
        front(TaggedPrinter.profile, printer)

        stretch("and then I said", TaggedPrinter.buroojs(31.0))
        next()
        stretch("and now the news", TaggedPrinter.someoneElses(31.0))
        next()

        assertEquals("one window each, of 6 s", listOf(OwnVoiceCheck.WINDOW_SAMPLES, OwnVoiceCheck.WINDOW_SAMPLES), printer.printed)
    }

    // T-283 round 2 (Opus 2): the figure Recipe 3 reads is the age of the stretch a transcript is paired with: what
    // STALE_MS is checked against. A number only.
    @Test fun `each transcript logs how long after its pause it came, as a number`() = runBlocking {
        front(TaggedPrinter.profile, TaggedPrinter())
        ready()
        org.robolectric.shadows.ShadowLog.clear()
        spoken(TaggedPrinter.buroojs(1.5))
        // SharedFlow.emit hands off SpeechEnded before its collector necessarily reads the clock.
        withTimeout(5_000) {
            while (org.robolectric.shadows.ShadowLog.getLogsForTag("RadioVoiceFront").none { it.msg.startsWith("pause atMs=") })
                delay(1)
        }
        clock.addAndGet(1_200)
        transcript("what's the weather")
        next()

        val lines = org.robolectric.shadows.ShadowLog.getLogsForTag("RadioVoiceFront").map { it.msg }
        val age = lines.firstNotNullOfOrNull { Regex("""transcript paired with a stretch whose pause was (\d+) ms ago""").find(it)?.groupValues?.get(1)?.toLong() }
        assertTrue("logged an age of at least the 1200 ms it waited: $age in $lines", age != null && age in 1_200..2_500)
        assertTrue("no words in the log", lines.none { "weather" in it })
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
