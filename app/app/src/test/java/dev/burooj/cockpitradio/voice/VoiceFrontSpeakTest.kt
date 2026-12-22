package dev.burooj.cockpitradio.voice

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * T-230, Hydrogen's review of PR #5: when one reply replaces another, the first one's end must not
 * clear the second's audio focus, and the first one's start must not be reported after its stop.
 *
 * The pipeline here, like a slow native renderer, ignores cancellation until the test lets each
 * reply go.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontSpeakTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val audio = app.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipeline = GatedPipeline()
    private val heard = CopyOnWriteArrayList<String>()
    private val makingTrack = CountDownLatch(1)
    private val finishTrack = CountDownLatch(1)
    private val tracks = CopyOnWriteArrayList<RecordingTrack>()
    private val trackCalls = AtomicInteger()
    /** Holds u1 just before it asks for focus, when set. */
    @Volatile private var holdFirstReply: CountDownLatch? = null
    private val firstReplyHeld = CountDownLatch(1)

    private val voice = VoiceFront(
        app, scope, System::currentTimeMillis,
        object : VoiceFront.Listener {
            override fun onModelsProgress(percent: Int) {}
            override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
            override fun onReady() {}
            override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
            override fun onEndOfTurn() {}
            override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {
                heard += "$utteranceId:" + if (started) "started" else if (finished) "finished" else "stopped"
            }
            override fun onInterrupted(reason: String) {}
            override fun onProblem(message: String) {}
        },
        // The track takes a while to make, as a real one can: the test acts meanwhile.
        trackFactory = { rate ->
            // The first track asked for is the slow one; any later one comes at once.
            val callNo = trackCalls.incrementAndGet()
            if (callNo == 1) {
                makingTrack.countDown()
                finishTrack.await(10, TimeUnit.SECONDS)
            }
            RecordingTrack(rate, callNo).also { tracks += it }
        },
        beforeFocus = { id ->
            val hold = holdFirstReply
            if (id == "u1" && hold != null) {
                firstReplyHeld.countDown()
                hold.await(10, TimeUnit.SECONDS)
            }
        },
        openPrimer = { AutoCloseable { } },
        callFocus = { callFocus },
    )

    /** Whether the call has the audio on a Telecom call (T-277). Null: Radio asks Android, as in every other call. */
    @Volatile private var callFocus: Boolean? = null

    @After fun tearDown() {
        pipeline.gates.forEach { it.countDown() }
        pipeline.holdAfterChunk?.countDown()
        finishTrack.countDown()
        scope.cancel()
    }

    @Test fun `a reply's end doesn't give up the next reply's audio focus`() = runBlocking<Unit> {
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "The first reply.", "")
        assertTrue("u1 is rendering", pipeline.entered[0].await(2, TimeUnit.SECONDS))
        voice.speak("u2", "The second reply.", "")
        assertTrue("u2 is rendering", pipeline.entered[1].await(2, TimeUnit.SECONDS))

        // u1's renderer returns now, and u1 ends: the first reply is over while the second plays.
        withTimeout(5_000) {
            voice.spoken.onSubscription { pipeline.gates[0].countDown() }.first { it.utteranceId == "u1" }
        }

        val held = shadowOf(audio).lastAudioFocusRequest
        val given = shadowOf(audio).lastAbandonedAudioFocusRequest
        assertNotSame("u2's request is still held", given, held.audioFocusRequest)
    }

    @Test fun `a reply stopped while its track is being made reports no start after the stop`() = runBlocking<Unit> {
        pipeline.chunkAfterGate = true
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "A reply.", "")
        assertTrue("u1 is rendering", pipeline.entered[0].await(2, TimeUnit.SECONDS))
        pipeline.gates[0].countDown() // its first chunk arrives
        assertTrue("the track is being made", makingTrack.await(2, TimeUnit.SECONDS))

        voice.stopPlayback() // barge-in, while the track is still being made

        withTimeout(5_000) {
            voice.spoken.onSubscription { finishTrack.countDown() }.first { it.utteranceId == "u1" }
        }
        assertEquals(listOf("u1:stopped"), heard.toList())
    }

    @Test fun `a reply replaced before it asks for focus doesn't give up the next reply's focus`() = runBlocking<Unit> {
        // u1 is held just before it asks for focus; u2 replaces it, asks, and is held rendering.
        holdFirstReply = CountDownLatch(1)
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "The first reply.", "")
        assertTrue("u1 is held before its focus request", firstReplyHeld.await(2, TimeUnit.SECONDS))
        voice.speak("u2", "The second reply.", "")
        assertTrue("u2 is rendering, holding focus", pipeline.entered[0].await(2, TimeUnit.SECONDS))

        // Now u1 gets to the focus request: it was replaced, asks for nothing, and ends.
        withTimeout(5_000) {
            voice.spoken.onSubscription { holdFirstReply!!.countDown() }.first { it.utteranceId == "u1" }
        }

        assertEquals(
            "nothing was given up: u1 held nothing, and u2 still holds its request",
            null, shadowOf(audio).lastAbandonedAudioFocusRequest,
        )
    }

    @Test fun `a track made late for a replaced reply is released and doesn't replace the current one`() = runBlocking<Unit> {
        pipeline.chunkAfterGate = true
        // u2 goes on rendering after its chunk, as a long reply does.
        pipeline.holdAfterChunk = CountDownLatch(1)
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "The first reply.", "")
        assertTrue("u1 is rendering", pipeline.entered[0].await(2, TimeUnit.SECONDS))
        pipeline.gates[0].countDown() // u1's first chunk arrives: its track is slow to make
        assertTrue("u1's track is being made", makingTrack.await(2, TimeUnit.SECONDS))

        // u2 replaces u1, and its track comes at once and plays.
        voice.speak("u2", "The second reply.", "")
        assertTrue("u2 is rendering", pipeline.entered[1].await(2, TimeUnit.SECONDS))
        pipeline.gates[1].countDown()
        val deadline = System.currentTimeMillis() + 2_000
        while (heard.none { it == "u2:started" } && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("u2 started", heard.contains("u2:started"))

        // u1's track arrives late.
        withTimeout(5_000) {
            voice.spoken.onSubscription { finishTrack.countDown() }.first { it.utteranceId == "u1" }
        }
        val late = tracks.single { it.callNo == 1 }
        assertTrue("the late track was released", late.calls.contains("release"))
        assertFalse("and never played", late.calls.contains("play"))

        // The current reply's track is still the one the front controls: stopping the reply pauses it.
        val current = tracks.single { it.callNo == 2 }
        assertTrue("u2's track played", current.calls.contains("play"))
        voice.stopPlayback()
        // Paused by stopPlayback itself, on this thread (the reply's own job pauses it later too, on its own).
        assertTrue("stopping u2 paused its own track", current.pausedBy.contains(Thread.currentThread()))
    }

    // T-218, #35 round 3 (Opus 1): "finished" means it played. A spoken approval counts as heard only after one.

    @Test fun `a reply that can't get the audio reports a stop, never a finish`() = runBlocking<Unit> {
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        assertTrue(voice.adopt(pipeline))
        withTimeout(5_000) {
            voice.spoken.onSubscription { voice.speak("u1", "Otto wants to run touch /tmp/x. Yes or no?", "") }
                .first { it.utteranceId == "u1" }
            while (heard.isEmpty()) kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf("u1:stopped"), heard.toList())
    }

    // T-277: Telecom locks focus for a call it has registered, so Android refuses Radio's own requests.
    @Test fun `a reply on a Telecom call plays although Android refuses Radio focus`() = telecomReply(held = false, "u1:started", "u1:finished")
    @Test fun `a reply that comes while Telecom holds the call isn't spoken`() = telecomReply(held = true, "u1:stopped")

    private fun telecomReply(held: Boolean, vararg reports: String) = runBlocking<Unit> {
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        callFocus = !held
        pipeline.chunkAfterGate = true
        finishTrack.countDown()
        assertTrue(voice.adopt(pipeline))
        pipeline.gates[0].countDown()
        withTimeout(5_000) {
            voice.spoken.onSubscription { voice.speak("u1", "A reply.", "") }.first { it.utteranceId == "u1" }
            while (heard.size < reports.size) kotlinx.coroutines.delay(5)
        }
        assertEquals(reports.toList(), heard.toList())
        assertEquals(null, shadowOf(audio).lastAudioFocusRequest)
    }

    @Test fun `a reply that played reports its start, then a finish`() = runBlocking<Unit> {
        pipeline.chunkAfterGate = true
        finishTrack.countDown() // the track comes at once
        assertTrue(voice.adopt(pipeline))
        withTimeout(5_000) {
            voice.spoken.onSubscription {
                voice.speak("u1", "A reply.", "")
                pipeline.gates[0].countDown()
            }.first { it.utteranceId == "u1" }
            while (heard.size < 2) kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf("u1:started", "u1:finished"), heard.toList())
    }

    /** A real track that remembers what it was asked to do. */
    private class RecordingTrack(rate: Int, val callNo: Int) : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        4096, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        val calls = CopyOnWriteArrayList<String>()
        val pausedBy = CopyOnWriteArrayList<Thread>()
        override fun play() { calls += "play"; super.play() }
        override fun pause() { calls += "pause"; pausedBy += Thread.currentThread(); super.pause() }
        override fun release() { calls += "release"; super.release() }
    }

    private class GatedPipeline : SpeechPipeline {
        val entered = List(2) { CountDownLatch(1) }
        val gates = List(2) { CountDownLatch(1) }
        @Volatile var chunkAfterGate = false
        /** When set, a reply keeps rendering after its chunk until this is released. */
        @Volatile var holdAfterChunk: CountDownLatch? = null
        private var calls = 0

        override val events: SharedFlow<SpeechEvent> = MutableSharedFlow()
        override val state = PipelineState.Idle
        override val nnapiFallbackReason: String? = null
        override fun start() {}
        override fun stop() {}
        override fun pushAudio(samples: FloatArray) {}
        override fun resumeListening() {}
        override fun close() {}

        override fun synthesizeStreaming(
            text: String, language: String, voice: String,
            onChunk: (result: SpeechSynthesisResult, isFinal: Boolean) -> Unit,
        ) {
            val n = synchronized(this) { calls++ }
            entered[n].countDown()
            gates[n].await(10, TimeUnit.SECONDS)
            if (chunkAfterGate) onChunk(SpeechSynthesisResult(sampleRate = 24_000, pcm16 = ByteArray(960)), true)
            if (n == 1) holdAfterChunk?.await(10, TimeUnit.SECONDS)
        }
    }
}
