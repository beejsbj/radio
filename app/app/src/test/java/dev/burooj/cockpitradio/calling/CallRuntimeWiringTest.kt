package dev.burooj.cockpitradio.calling

import android.app.Application
import android.content.Context
import android.media.AudioManager
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import audio.soniqo.speech.SpeechSynthesisResult
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.voice.AudioInput
import dev.burooj.cockpitradio.voice.ModelNetwork
import dev.burooj.cockpitradio.voice.ModelPlatform
import dev.burooj.cockpitradio.voice.SpeechModelStore
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.voice.VoiceFront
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T-345 (a), from Sonnet's review of #46: the lock wiring inside [CallRuntime] itself, which no test built before.
 * A whole runtime runs here, with [FakeBackend] as the bot and a real [VoiceFront] on a stand-in pipeline and model
 * store (no native library, no download). The test speaks for the microphone through the runtime's own listener; the
 * speaker is the front's, so what the call says is what the pipeline was asked to render.
 *
 * Each test pins one wiring point; breaking it turns that test red:
 *  - `startedLocked` passed to the engine as the call starts (both ways);
 *  - the ticker telling the engine the phone has locked ([LockChanges] into [dev.burooj.cockpitradio.call.CallEvent.PhoneLocked]);
 *  - `lockedNow` given to [CardAnswers]: without it a spoken yes could approve while the phone is locked;
 *  - `cutIfDucked` passed from the engine's [dev.burooj.cockpitradio.call.CallAction.Speak] to the front.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class CallRuntimeWiringTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val audio = app.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val otto = CallBot("otto", "Otto", voice = "")
    private val backend = FakeBackend("""{"contract":"v0","bots":[{"id":"otto","name":"Otto"}]}""", null, stayOpen = true)
    private val pipeline = RecordingPipeline()
    private val locked = AtomicBoolean(false)

    /** The runtime's own listener, as the front was given it: the test speaks through it. */
    private lateinit var heard: VoiceFront.Listener
    private val stopped = CopyOnWriteArrayList<String>()
    private val finished = CopyOnWriteArrayList<String>()
    private val readIds = CopyOnWriteArrayList<String>()
    private var runtime: CallRuntime? = null

    private val store = SpeechModelStore(scope, object : ModelPlatform {
        override fun bytesToFetch(context: Context, engine: VoiceEngine) = 0L
        override fun network(context: Context) = ModelNetwork.Unmetered
        override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit) = "/no/such/models"
    })

    @org.junit.Before fun logs() { org.robolectric.shadows.ShadowLog.stream = System.out }

    @After fun tearDown() {
        runtime?.end()
        pipeline.release()
        scope.cancel()
    }

    /** A hands-free call to Otto, started with the phone [startedLocked], up and listening. */
    private fun call(startedLocked: Boolean): CallRuntime {
        val r = CallRuntime(
            app, backend, otto, onEnded = {},
            settings = CallSettings(handsFree = true),
            judge = FallbackJudge(chain = null),
            startedLocked = startedLocked,
            lockedNow = { locked.get() },
            voiceFront = { listener ->
                heard = listener
                VoiceFront(
                    app, scope, System::currentTimeMillis,
                    object : VoiceFront.Listener by listener {
                        override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {
                            if (!started && !finished) stopped += utteranceId
                            if (finished) this@CallRuntimeWiringTest.finished += utteranceId
                            listener.onPlayback(utteranceId, started, finished)
                        }
                    },
                    handsFree = true, input = SilentInput(), buildPipeline = { pipeline }, models = store,
                    beforeFocus = { readIds += it },
                )
            },
        )
        runtime = r
        r.start()
        waitFor("the call is up") { r.state.value.phase == CallPhase.Ready }
        return r
    }

    private fun approvalAsked() = backend.approvalRequested("otto", "a1", "rm -r /tmp/x")

    private fun reading(): String {
        waitFor("the card is read out") { pipeline.texts.any { it.startsWith("Otto wants to") } }
        return pipeline.texts.first { it.startsWith("Otto wants to") }
    }

    @Test fun `a call started unlocked asks for a yes or no`() {
        call(startedLocked = false)
        approvalAsked()

        val read = reading()
        assertTrue(read, read.endsWith("Yes or no?"))
    }

    @Test fun `a call started locked reads the card as being on the phone`() {
        // Still locked: the ticker has nothing to tell, so only the start says the call is locked.
        locked.set(true)
        call(startedLocked = true)
        approvalAsked()

        val read = reading()
        assertTrue(read, read.endsWith("on the phone."))
        assertFalse(read, read.contains("Yes or no?"))
    }

    @Test fun `the ticker tells the engine the phone locked mid-call, so the next card is read as on the phone`() {
        call(startedLocked = false)
        locked.set(true)
        // The ticker runs every second: two of them have passed.
        Thread.sleep(2_500)
        approvalAsked()

        val read = reading()
        assertTrue(read, read.endsWith("on the phone."))
    }

    @Test fun `a yes said after the phone locked, before the engine heard of it, is never sent`() {
        call(startedLocked = false)
        approvalAsked()
        assertTrue(reading().endsWith("Yes or no?"))
        val id = readIds.last()
        waitFor("the reading has played out whole") { id in finished }

        // The screen goes dark as he answers: only the check at the answer can catch it.
        locked.set(true)
        says("yes")

        waitFor("the call says why it didn't answer") { pipeline.texts.any { it.startsWith("The phone is locked") } }
        assertEquals("nothing reached the bot's card", emptyList<Triple<String, String, String>>(), backend.answers.toList())
    }

    @Test fun `a card's reading ducked under another app is stopped, so it can be read again`() {
        pipeline.hold = true
        call(startedLocked = false)
        approvalAsked()
        reading()
        val id = readIds.last()

        shadowOf(audio).lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        waitFor("the reading is reported stopped") { id in stopped }
    }

    /** Burooj says [text] after a second's pause, as the microphone and the turn model report it. */
    private fun says(text: String) {
        advance(1_000)
        val from = elapsed()
        heard.onSpeechStarted(from)
        advance(600)
        heard.onSegment(from, from + 500, text)
        heard.onTurnModel(from + 500, 0.99f)
    }

    private val startElapsed = android.os.SystemClock.elapsedRealtime()
    private fun elapsed(): Long = android.os.SystemClock.elapsedRealtime() - startElapsed

    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    private fun waitFor(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out: $what (said: ${pipeline.texts}; call: ${runtime?.state?.value?.phase}, ${runtime?.state?.value?.problem})")
            Thread.sleep(20)
        }
    }

    private class SilentInput : AudioInput {
        override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? = null
        override fun stop() {}
    }

    /**
     * Records each line it is asked to render, and hands back one short chunk, so the line plays and is reported
     * finished. With [hold], it renders nothing until it is cancelled, as a long reading still playing would.
     */
    private class RecordingPipeline : SpeechPipeline {
        val texts = CopyOnWriteArrayList<String>()
        @Volatile var hold = false
        private val lock = Object()
        private var cancels = 0
        private var released = false

        fun release() = synchronized(lock) { released = true; lock.notifyAll() }

        override val events: SharedFlow<SpeechEvent> = MutableSharedFlow()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun close() {}
        override fun cancelSynthesis() = synchronized(lock) { cancels++; lock.notifyAll() }

        override fun synthesizeStreaming(
            text: String, language: String, voice: String,
            onChunk: (result: SpeechSynthesisResult, isFinal: Boolean) -> Unit,
        ) {
            texts += text
            if (hold) {
                synchronized(lock) {
                    val seen = cancels
                    while (cancels == seen && !released) lock.wait(50)
                }
                return
            }
            onChunk(SpeechSynthesisResult(sampleRate = 24_000, pcm16 = ByteArray(960)), true)
        }
    }
}
