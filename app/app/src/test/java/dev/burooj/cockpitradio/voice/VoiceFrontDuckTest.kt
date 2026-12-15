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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * T-217: the front turns a reply down while the call decides what Burooj said over it, and back up after. The reply
 * is rendered by a pipeline that hands over chunks one after another, played on tracks that record their volume.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontDuckTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipeline = ChunkPipeline()
    private val tracks = CopyOnWriteArrayList<VolumeTrack>()

    private val voice = VoiceFront(
        app, scope, { 0L },
        object : VoiceFront.Listener {
            override fun onModelsProgress(percent: Int) {}
            override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
            override fun onReady() {}
            override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
            override fun onEndOfTurn() {}
            override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
            override fun onInterrupted(reason: String) {}
            override fun onProblem(message: String) {}
        },
        trackFactory = { VolumeTrack().also { tracks += it } },
    )

    @After fun tearDown() = scope.cancel()

    private fun speak(id: String) = runBlocking {
        withTimeout(10_000) {
            voice.spoken.onSubscription { voice.speak(id, "A reply.", "") }.first { it.utteranceId == id }
        }
    }

    @Test fun `a duck turns the playing reply down, and an unduck brings it back`() {
        assertTrue(voice.adopt(pipeline))
        // Burooj speaks over the second chunk; the judge says "mm-hm" before the third.
        pipeline.beforeChunk = { i -> if (i == 1) voice.duck() else if (i == 2) voice.unduck() }

        speak("u1")

        val volumes = tracks.single().volumes
        assertEquals("down, then back up", 2, volumes.size)
        assertTrue("turned down: ${volumes[0]}", volumes[0] < 0.5f)
        assertEquals(1f, volumes[1])
    }

    @Test fun `a reply ducked before its first audio starts turned down`() {
        assertTrue(voice.adopt(pipeline))
        pipeline.beforeChunk = { i -> if (i == 0) voice.duck() }

        speak("u1")

        assertTrue("set before it played: ${tracks.single().volumes}", tracks.single().volumes.single() < 0.5f)
    }

    @Test fun `the next reply plays at full volume, whatever the last one was left at`() {
        assertTrue(voice.adopt(pipeline))
        pipeline.beforeChunk = { i -> if (i == 1) voice.duck() }
        speak("u1")
        pipeline.beforeChunk = { }

        speak("u2")

        assertEquals("never turned down", emptyList<Float>(), tracks.last().volumes)
    }

    private class ChunkPipeline : SpeechPipeline {
        /** Runs before chunk i is handed over. */
        @Volatile var beforeChunk: (Int) -> Unit = { }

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
            repeat(3) { i ->
                beforeChunk(i)
                onChunk(SpeechSynthesisResult(sampleRate = 24_000, pcm16 = ByteArray(4_800)), i == 2)
            }
        }
    }

    /** A track that plays at once and records each volume it is set to. */
    private class VolumeTrack : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        4096, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        val volumes = CopyOnWriteArrayList<Float>()

        override fun setVolume(gain: Float): Int {
            volumes += gain
            return SUCCESS
        }
        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int = sizeInBytes
        override fun getPlayState(): Int = PLAYSTATE_PLAYING
        override fun getPlaybackHeadPosition(): Int = Int.MAX_VALUE
    }
}
