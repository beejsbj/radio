package dev.burooj.cockpitradio.calling

import android.media.AudioManager
import android.os.SystemClock
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.voice.CallVoice
import dev.burooj.cockpitradio.voice.CapturePermit
import dev.burooj.cockpitradio.voice.TaggedPrinter
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** T-273: a phone call can take the audio before the voice front has a microphone to interrupt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneHoldDuringStartupTest {
    private val call = CallRuntimeHarness()
    private val devices = FakeCallAudio()
    private val audio = CallAudio(devices) { held ->
        if (held) runtime.holdBegan() else runtime.resumeAfterHold()
    }
    private val modelsReady = CompletableDeferred<Unit>()
    private val ended = AtomicBoolean()
    private val lockChecks = AtomicInteger()
    private val attempts = CopyOnWriteArrayList<Int>()
    private var beforeRecorderStart: (() -> Unit)? = null
    private lateinit var runtime: CallRuntime
    private lateinit var voice: FakeCallVoice
    private var startedAt = 0L

    @After fun close() {
        try {
            audio.stop()
            if (::runtime.isInitialized && !ended.get()) endCall()
        } finally {
            call.close()
        }
    }

    // The harness's usual start waits for an open microphone. Drive the same runtime and fake
    // front here so the phone can ring while prepare() is still loading the models.
    private fun start(handsFree: Boolean = true, audioAlreadyHeld: Boolean = false) {
        startedAt = SystemClock.elapsedRealtime()
        runtime = CallRuntime(
            call.app, call.backend, call.bot, onEnded = { ended.set(true) },
            settings = CallSettings(handsFree = handsFree, cues = false),
            judge = FallbackJudge(chain = null), ownVoice = TaggedPrinter.profile,
            startedLocked = true, lockedNow = { lockChecks.incrementAndGet(); true },
            voiceFront = { listener ->
                voice = FakeCallVoice(listener, call.app.getSystemService(AudioManager::class.java))
                object : CallVoice by voice {
                    override suspend fun prepare() {
                        listener.onModelsProgress(50)
                        modelsReady.await()
                        voice.prepare()
                    }

                    override fun openGate(permit: CapturePermit): Boolean {
                        beforeRecorderStart?.invoke()
                        if (permit.held) return false
                        val mode = devices.mode
                        attempts += mode
                        // The phone already owns the microphone. No capture started, so the front
                        // never reports an interruption that could close the engine's gate.
                        return mode != AudioManager.MODE_IN_CALL && mode != AudioManager.MODE_RINGTONE && voice.openGate(permit)
                    }
                }
            },
        )
        if (audioAlreadyHeld) audio.start()
        runtime.start()
        call.waitFor("the call has started and the voice models are loading") {
            runtime.state.value.phase == CallPhase.Preparing(50) && call.backend.streamRequests.isNotEmpty()
        }
    }

    private fun finishLoading() {
        modelsReady.complete(Unit)
        call.waitFor("the runtime processed the ready callback") { runtime.state.value.phase !is CallPhase.Preparing }
    }

    private fun readyWhileHeld() {
        assertTrue(runtime.state.value.held)
        finishLoading()
        assertEquals("microphone attempts while held", emptyList<Int>(), attempts)
        assertFalse(voice.isListening)
    }

    private fun resumeAndAsk(openings: Int = 1) {
        devices.phone(AudioManager.MODE_NORMAL)
        call.waitFor("hands-free capture after the phone call") { voice.isListening }
        assertFalse(runtime.state.value.held)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        val from = SystemClock.elapsedRealtime() - startedAt
        voice.heard.onSpeechStarted(from)
        ShadowSystemClock.advanceBy(Duration.ofMillis(600))
        voice.heard.onSegment(from, from + 500, "Otto, what time is it", OwnVoice.Burooj)
        voice.heard.onTurnModel(from + 500, 0.99f)
        call.waitFor("Otto receives the first turn after the hold") { call.backend.voiceTurns.isNotEmpty() }
        assertEquals(listOf("Otto, what time is it"), call.backend.voiceTurns.map { it.second })
        assertEquals(openings, attempts.count { it == AudioManager.MODE_IN_COMMUNICATION })
    }

    private fun endCall() {
        runtime.end()
        call.waitFor("the runtime shut down") { ended.get() }
    }

    @Test fun `a call starting on hold waits for the phone before opening the microphone`() {
        devices.phone(AudioManager.MODE_IN_CALL)
        start(audioAlreadyHeld = true)
        readyWhileHeld()
        // The engine drops events before CallStarted. Its first idle tick after ten minutes
        // would end this call if the runtime only set the flag without replaying the hold.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
        val before = lockChecks.get()
        call.waitFor("a full idle tick while held") { lockChecks.get() >= before + 2 || ended.get() }
        assertFalse(ended.get())
        resumeAndAsk()
    }

    @Test fun `a phone ringing while the models load also holds the microphone`() {
        start()
        audio.start()
        devices.phone(AudioManager.MODE_RINGTONE)
        readyWhileHeld()
        resumeAndAsk()
    }

    @Test fun `a refused start just before the hold is reported retries on return`() {
        devices.phone(AudioManager.MODE_IN_CALL)
        start()
        // The ready callback beat the service's hold notification. Android already owns the audio.
        finishLoading()
        assertEquals(listOf(AudioManager.MODE_IN_CALL), attempts)
        assertFalse(voice.isListening)
        audio.start()
        resumeAndAsk()
    }

    @Test fun `push to talk waits for a press after the hold`() {
        start(handsFree = false)
        audio.start()
        devices.phone(AudioManager.MODE_RINGTONE)
        readyWhileHeld()
        runtime.talk()
        devices.phone(AudioManager.MODE_NORMAL)
        endCall() // Drain the runtime's serial queue, including the resume.
        assertTrue(attempts.isEmpty())
    }

    @Test fun `a return before the models are ready opens the microphone only once`() {
        start()
        audio.start()
        devices.phone(AudioManager.MODE_RINGTONE)
        devices.phone(AudioManager.MODE_NORMAL)
        finishLoading()
        call.waitFor("the first opening after the early return") { voice.isListening }
        assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION), attempts)
    }

    @Test fun `another phone call during recorder setup invalidates the pending start`() {
        start()
        audio.start()
        devices.phone(AudioManager.MODE_RINGTONE)
        readyWhileHeld()
        beforeRecorderStart = {
            beforeRecorderStart = null
            devices.phone(AudioManager.MODE_IN_CALL)
        }
        devices.phone(AudioManager.MODE_NORMAL)
        call.waitFor("a new hold while preparing the recorder") { runtime.state.value.held }
        resumeAndAsk()
        assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION), attempts)
    }

    @Test fun `a short phone call retires the old microphone even before it reports its interruption`() {
        start()
        audio.start()
        finishLoading()
        assertTrue(voice.isListening)
        devices.phone(AudioManager.MODE_IN_CALL)
        devices.phone(AudioManager.MODE_NORMAL)
        // The old read completes after the return. Even if it was still current on the reader
        // thread, the queued return precedes its error on the call's serial queue.
        voice.heard.onInterrupted("old microphone stopped") { attempts.size == 1 }
        resumeAndAsk(openings = 2)
        assertTrue(voice.isListening)
        assertFalse(runtime.state.value.problem == "old microphone stopped")

        voice.heard.onInterrupted("current microphone stopped") { attempts.size == 2 }
        call.waitFor("a real failure still closes the current microphone") { !voice.isListening }
        assertEquals("current microphone stopped", runtime.state.value.problem)
    }

    @Test fun `a late ready callback and return cannot reopen an ended call`() {
        start()
        audio.start()
        devices.phone(AudioManager.MODE_IN_CALL)
        endCall()
        voice.heard.onReady()
        devices.phone(AudioManager.MODE_NORMAL)
        assertEquals(CallPhase.Ended, runtime.state.value.phase)
        assertTrue(attempts.isEmpty())
        assertFalse(voice.isListening)
    }
}
