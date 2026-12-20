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
import audio.soniqo.speech.SpeechSynthesizerConfig
import dev.burooj.cockpitradio.call.Stalls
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * T-237 and the review of PR #8 (T-231): what a spoken reply's timing reports about gaps.
 *
 * The reply is rendered by a scripted pipeline that says what time each chunk arrives at (the
 * front's clock is the test's), and played on a track whose platform counters the test controls.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceFrontGapTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val now = AtomicLong(1_000)
    private val pipeline = ScriptedPipeline(now)
    private val track = ControlledTrack()
    @Volatile private var openPrimer: () -> AutoCloseable = { AutoCloseable { } }
    /** What the front told the call when each reply stopped playing: id, finished, stalls (T-310). */
    private val stopped = java.util.concurrent.CopyOnWriteArrayList<Triple<String, Boolean, Stalls?>>()
    private val playbackEnded = CountDownLatch(1)
    /** How long making the reply's track takes, on the test's clock. */
    @Volatile private var trackTakes = 0L
    /** Runs on every read of the front's clock; a time it returns is the read's (T-351's races). */
    @Volatile private var clockHook: (() -> Long?)? = null
    /** Runs on a reply's own thread before it asks for focus (T-351's races). */
    @Volatile private var focusHook: ((String) -> Unit)? = null

    private val voice = VoiceFront(
        app, scope, { clockHook?.invoke() ?: now.get() },
        object : VoiceFront.Listener {
            override fun onModelsProgress(percent: Int) {}
            override suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean) = false
            override fun onReady() {}
            override fun onSegment(startedAt: Long, endedAt: Long, transcript: String) {}
            override fun onEndOfTurn() {}
            override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean) {}
            override fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean, stalls: Stalls?) {
                if (!started) {
                    stopped += Triple(utteranceId, finished, stalls)
                    playbackEnded.countDown()
                }
            }
            override fun onInterrupted(reason: String) {}
            override fun onProblem(message: String) {}
        },
        trackFactory = { now.addAndGet(trackTakes); track },
        beforeFocus = { id -> focusHook?.invoke(id) },
        openPrimer = { openPrimer() },
    )

    @After fun tearDown() {
        track.tailMayRun.countDown()
        scope.cancel()
    }

    private fun speak(
        id: String = "u1", cutIfDucked: Boolean = false, verifiedResult: Boolean = false, text: String = "A reply.",
        beginPlayback: () -> Boolean = { true },
    ): SpokenTiming = runBlocking {
        assertTrue(voice.adopt(pipeline))
        withTimeout(10_000) {
            voice.spoken.onSubscription {
                voice.speak(id, text, "", cutIfDucked = cutIfDucked, verifiedResult = verifiedResult, beginPlayback = beginPlayback)
            }
                .first { it.utteranceId == id }
        }
    }

    @Test fun aPostponedReportWritesNeitherChimeNorSpeech() {
        pipeline.chunks = listOf(0L to 960, 20L to 960)
        val writes = mutableListOf<Int>()
        track.capture = { writes += it.size }
        var attempts = 0
        val timing = speak(verifiedResult = true) { ++attempts > 1 }
        assertEquals(1, attempts)
        assertNull(timing.failed)
        assertNull(timing.firstAudioMs)
        assertTrue(writes.isEmpty())
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun aDrainedPrefixCannotFinishACard() = prefix(card = true)
    @Test fun aDrainedPrefixCannotReleaseARepeat() = prefix(card = false)

    private fun prefix(card: Boolean) {
        pipeline.chunks = listOf(0L to 24_000)
        pipeline.truncated = "A reply."
        val timing = speak(cutIfDucked = card, verifiedResult = !card)
        assertNotNull(timing.firstAudioMs)
        assertNotNull(timing.failed)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun eachSentenceOfACardNeedsItsOwnFinalChunk() {
        voice.tuning = SpeechTuning(firstSentenceAlone = true)
        pipeline.chunks = listOf(0L to 24_000)
        pipeline.truncated = "Allow it?"
        val timing = speak(cutIfDucked = true, text = "Otto wants to send the draft. Allow it?")
        assertEquals(2, timing.chunks)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun liveBuffersOnlyACompleteLocalReading() {
        assertTrue(voice.adopt(pipeline))
        pipeline.chunks = listOf(0L to 960, 10L to 480)
        pipeline.truncated = "Allow it?"
        val config = SpeechSynthesizerConfig()
        assertNull(voice.synthesizeReading(config, "Allow it?", ""))
        val report = checkNotNull(voice.synthesizeReading(config, "Otto reported a failure.", ""))
        assertEquals(24_000, report.sampleRate)
        assertArrayEquals(samples(960) + samples(480), report.pcm16)
    }

    @Test fun silenceCannotFinishAnApproval() = silentReading(card = true)
    @Test fun silenceCannotPlayTheResultChimeOrReleaseARepeat() = silentReading(card = false)

    private fun silentReading(card: Boolean) {
        pipeline.silentChunks = 2
        pipeline.chunks = listOf(0L to 24_000, 300L to 12_000)
        track.headPosition = 30_000
        val writes = mutableListOf<Int>()
        track.capture = { writes += it.size }

        val timing = speak(cutIfDucked = card, verifiedResult = !card)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
        assertNull(timing.firstAudioMs)
        assertEquals(emptyList<Int>(), writes)
    }

    @Test fun `a verified Live result in Direct plays the chime once with the first speech and counts its duration`() {
        val writes = mutableListOf<ByteArray>()
        track.capture = { writes += it }
        val first = ResultChime.prepend(samples(24_000), 24_000)
        assertTrue(first.size > 24_000)
        val firstMs = first.size / 48L // 24 kHz, 16-bit mono
        // Neither an empty nor an all-zero callback may start the chime.
        pipeline.silentChunks = 2
        pipeline.chunks = listOf(0L to 0, 10L to 960, 30L to 24_000, (30L + firstMs) to 12_000)

        val timing = speak(verifiedResult = true)

        assertEquals(2, writes.size)
        assertArrayEquals(first, writes[0])
        assertArrayEquals(samples(12_000), writes[1])
        assertEquals(30L, timing.firstAudioMs)
        assertEquals(firstMs + 250L, timing.audioMs)
        assertEquals(0, timing.gaps)
    }

    @Test fun shortRecoveredWriteCannotConfirmPlaybackOfOnlyTheChime() {
        pipeline.chunks = listOf(0L to 24_000)
        track.writeResult = 2
        assertNotNull(speak(verifiedResult = true).failed)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun aRecoveredReportMustReachTheEndOfTheTrack() {
        pipeline.chunks = listOf(0L to 24_000)
        track.stoppedEarly = true
        assertNotNull(speak(verifiedResult = true).failed)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun aShortWriteCannotFinishACardEvenAfterACompleteFirstChunk() {
        pipeline.chunks = listOf(0L to 24_000, 300L to 12_000)
        pipeline.beforeChunk = { if (it == 1) track.writeResult = 2 }

        assertNotNull(speak(cutIfDucked = true).failed)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun aCardCannotFinishWhenTheTrackStallsOneFrameShort() {
        pipeline.chunks = listOf(0L to 24_000)
        track.headPosition = 11_999
        track.inDrain = { now.addAndGet(5_000) } // Past the deadline, still PLAYSTATE_PLAYING.

        assertNotNull(speak(cutIfDucked = true).failed)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun anEmptyCardHasNoFirstAudioAndNeverFinishes() {
        pipeline.chunks = listOf(0L to 0)

        assertNull(speak(cutIfDucked = true).firstAudioMs)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun aCardFinishesAtItsLastFrameWithoutAResultChime() {
        val writes = mutableListOf<ByteArray>()
        track.capture = { writes += it }
        pipeline.silentChunks = 2
        pipeline.chunks = listOf(0L to 0, 10L to 960, 30L to 24_000, 330L to 12_000)
        track.headPosition = 18_000

        val timing = speak(cutIfDucked = true)

        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(true, stopped.single().second)
        assertNull(timing.failed)
        assertEquals(30L, timing.firstAudioMs)
        assertEquals(2, writes.size)
        assertArrayEquals(samples(24_000), writes[0])
        assertArrayEquals(samples(12_000), writes[1])
    }

    @Test fun stoppingACardDuringDrainReportsOneStopWithoutAnOutputFailure() {
        pipeline.chunks = listOf(0L to 24_000)
        track.headPosition = 1
        track.inDrain = { voice.stopPlayback() }

        assertNull(speak(cutIfDucked = true).failed)
        assertTrue(playbackEnded.await(5, TimeUnit.SECONDS))
        assertEquals(false, stopped.single().second)
    }

    @Test fun `the same words in an ordinary Direct reply play without a chime`() {
        val writes = mutableListOf<ByteArray>()
        track.capture = { writes += it }
        pipeline.chunks = listOf(30L to 24_000, 530L to 12_000)

        val timing = speak()

        assertEquals(2, writes.size)
        assertArrayEquals(samples(24_000), writes[0])
        assertArrayEquals(samples(12_000), writes[1])
        assertEquals(30L, timing.firstAudioMs)
        assertEquals(750L, timing.audioMs)
        assertEquals(0, timing.gaps)
    }

    @Test fun `a reply that renders slower than it plays reports its gaps and how long they lasted`() {
        // 500 ms of audio per chunk (24 kHz, 16-bit mono): at 0 ms, 300 ms (queued ahead), then 1400 ms
        // (the queue ended at 1000: a 400 ms gap).
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000, 1_400L to 24_000)

        val timing = speak()

        assertEquals(1, timing.gaps)
        assertEquals(400L, timing.gapMs)
    }

    // PR #36 round 2 (Opus, Haiku): playback starts when the track has its first chunk, not when the
    // chunk arrives from the renderer; a track that takes time to make is not a gap in the reply.
    @Test fun `a track that takes time to make is not counted as a gap`() {
        trackTakes = 600
        // 500 ms of audio per chunk; the first arrives at 0 and is written at 600, so it plays until 1100;
        // the second arrives at 700, well ahead of that.
        pipeline.chunks = listOf(0L to 24_000, 700L to 24_000)

        val timing = speak()

        assertEquals(0, timing.gaps)
        assertEquals(0L, timing.gapMs)
    }

    // PR #36 round 3 (Opus, Haiku): the track's buffer is smaller than a chunk, so the first write blocks
    // while the chunk plays. Playback began when that write began, not when it returned.
    @Test fun `a first write that blocks while its chunk plays does not hide a stall after it`() {
        // 2 s of audio in the first chunk; its write blocks 1,700 ms (until 300 ms are left in the buffer).
        // The queue ends at 2,000 ms after the write began; the next chunk arrives at 2,500: a 500 ms gap.
        var first = true
        track.inWrite = { if (first) { first = false; now.addAndGet(1_700) } }
        pipeline.chunks = listOf(0L to 96_000, 2_500L to 24_000)

        val timing = speak()

        assertEquals(1, timing.gaps)
        assertEquals(500L, timing.gapMs)
    }

    @Test fun `first audio is when the speaker got the first chunk, not when the blocked write returned`() {
        var first = true
        track.inWrite = { if (first) { first = false; now.addAndGet(1_700) } }
        pipeline.chunks = listOf(0L to 96_000)

        val timing = speak()

        // The reply was handed over at the clock's start (1,000): its first chunk reaches the track at once.
        assertEquals(0L, timing.firstAudioMs)
    }

    @Test fun `a smooth reply reports no gaps`() {
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000, 600L to 24_000)

        val timing = speak()

        assertEquals(0, timing.gaps)
        assertEquals(0L, timing.gapMs)
    }

    // Sonnet's review of PR #8, finding 2: the track's own count was read after the drain, where the
    // end of the stream (the queue running dry after the last write) counts as an underrun too.
    @Test fun `the platform's underrun count is read when rendering ends, not after the tail has played out`() {
        pipeline.chunks = listOf(0L to 24_000)
        track.endOfStreamIsAnUnderrun = true

        val timing = speak()

        assertTrue("the drain ran, and the tail ran dry", track.tailRan)
        assertEquals("the tail's underrun is not the reply's", 0, timing.underruns)
    }

    // Hydrogen's and Sonnet's review of PR #8: a first write that fails is not first audio.
    @Test fun `a reply whose first write fails reports no first audio`() {
        pipeline.chunks = listOf(0L to 24_000)
        track.writeResult = AudioTrack.ERROR_DEAD_OBJECT

        val timing = speak()

        assertNull("no audio reached the speaker", timing.firstAudioMs)
        assertNotNull(timing.failed)
    }

    // Sonnet's review of PR #8, finding 6: the primer's track is built outside the lock that a stop
    // takes, so a slow audio server can't hold a stop (or the focus listener, on the main thread).
    @Test fun `a stop doesn't wait for a primer that is still being built`() {
        val building = CountDownLatch(1)
        val mayFinish = CountDownLatch(1)
        openPrimer = {
            building.countDown()
            mayFinish.await(10, TimeUnit.SECONDS)
            AutoCloseable { }
        }
        pipeline.chunks = listOf(0L to 24_000)
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "A reply.", "")
        assertTrue("the primer is being built", building.await(5, TimeUnit.SECONDS))

        val stopped = CountDownLatch(1)
        Thread { voice.stopPlayback(); stopped.countDown() }.start()
        val returned = stopped.await(1, TimeUnit.SECONDS)
        mayFinish.countDown()

        assertTrue("stopPlayback waited for the primer's track to be built", returned)
    }

    private companion object {
        // A synthetic square wave. Silence is explicit in the tests that exercise it.
        fun samples(size: Int) = ByteArray(size) { if (it % 48 < 24) 8 else -8 }
    }

    private class ScriptedPipeline(private val now: AtomicLong) : SpeechPipeline {
        /** (the time the chunk arrives, its size in bytes), in order. */
        @Volatile var chunks: List<Pair<Long, Int>> = emptyList()
        @Volatile var truncated: String? = null
        @Volatile var silentChunks = 0
        /** When synthesis throws, after its last chunk, if it does (T-351). */
        @Volatile var throwsAt: Long? = null
        /** Runs before chunk number i (from 0) arrives (T-351). */
        @Volatile var beforeChunk: ((Int) -> Unit)? = null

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
            val start = now.get()
            chunks.forEachIndexed { i, (at, bytes) ->
                beforeChunk?.invoke(i)
                now.set(start + at)
                val pcm = if (i < silentChunks) ByteArray(bytes) else samples(bytes)
                onChunk(SpeechSynthesisResult(sampleRate = 24_000, pcm16 = pcm), i == chunks.lastIndex && text != truncated)
            }
            throwsAt?.let { now.set(start + it); throw IllegalStateException("synthesis failed") }
        }
    }

    /** A track whose write result and platform counters the test decides. */
    private class ControlledTrack : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        4096, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        val tailMayRun = CountDownLatch(1)
        @Volatile var writeResult: Int? = null
        @Volatile var endOfStreamIsAnUnderrun = false
        @Volatile var tailRan = false

        /** Runs inside a write, as the time it blocks (the buffer is smaller than a chunk, so a write waits for it to play). */
        @Volatile var inWrite: (() -> Unit)? = null
        @Volatile var capture: ((ByteArray) -> Unit)? = null

        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            capture?.invoke(audioData.copyOfRange(offsetInBytes, offsetInBytes + sizeInBytes))
            inWrite?.invoke()
            return writeResult ?: sizeInBytes
        }
        var stoppedEarly = false
        override fun getPlayState(): Int = if (stoppedEarly) PLAYSTATE_STOPPED else PLAYSTATE_PLAYING

        // Asked for by the drain loop, which only runs once everything has been written: the
        // moment the queue played out. After it, the platform counts one more underrun.
        /** Runs when the drain loop first asks how far the queue has played: the last chunk playing out. */
        @Volatile var inDrain: (() -> Unit)? = null
        var headPosition = Int.MAX_VALUE

        override fun getPlaybackHeadPosition(): Int {
            inDrain?.let { inDrain = null; it() }
            tailRan = true
            return if (stoppedEarly) 1 else headPosition
        }

        override fun getUnderrunCount(): Int = if (endOfStreamIsAnUnderrun && tailRan) 1 else 0
    }

    // PR #43 round 2 (Sonnet 2): the call hears the reply's stalls from the front, the gap counter's own.
    @Test fun `a smooth reply tells the call it had no stalls, not that it wasn't counted`() {
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000, 600L to 24_000)

        speak()

        assertTrue(playbackEnded.await(10, TimeUnit.SECONDS))
        assertEquals(Triple("u1", true, Stalls(0, 0)), stopped.single())
    }

    @Test fun `a reply that ran dry tells the call how often and for how long`() {
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000, 1_400L to 24_000)

        speak()

        assertTrue(playbackEnded.await(10, TimeUnit.SECONDS))
        assertEquals(Triple("u1", true, Stalls(1, 400)), stopped.single())
    }

    // PR #43 round 3 (Opus, Codex): a write blocks while its chunk plays, so a reply stopped inside a later write was
    // still playing. It must not report the time since the previous chunk's end as a stall under way.
    @Test fun `a reply stopped while a later chunk is being written reports no stall`() {
        // 500 ms chunks: the second arrives at 300 ms, long before the first ends at 500. The stop comes at 700 ms,
        // inside the second chunk's write, while it plays.
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000)
        stopsInside(write = 2, atMs = 700)

        assertEquals(Triple("u1", false, Stalls(0, 0)), stopped.first())
    }

    // PR #43 round 3 (M6): once every chunk is in, the queue playing out is the reply's end, not a stall under way.
    @Test fun `a reply stopped while its last chunk plays out reports no stall`() {
        // Both chunks written by 300 ms; together they play until 1,000 ms. The stop comes at 1,200 ms, as the drain
        // waits for the end: the renderer owes nothing, so nothing has run dry.
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000)
        stopsInside(write = null, atMs = 1_200)

        assertEquals(Triple("u1", false, Stalls(0, 0)), stopped.first())
    }

    // PR #43 round 4 (Sonnet r3 2): the other side of the before-write order. A real stall is still counted, exactly,
    // when the reply is stopped inside the write of the chunk that ended it.
    @Test fun `a reply stopped inside the write that ended a stall reports that stall`() {
        // The first chunk plays until 500 ms; the second arrives at 1,400 ms: 900 ms dry. The stop comes at 1,700 ms.
        pipeline.chunks = listOf(0L to 24_000, 1_400L to 24_000)
        stopsInside(write = 2, atMs = 1_700)

        assertEquals(Triple("u1", false, Stalls(1, 900)), stopped.first())
    }

    @Test fun `a write that blocks past its chunk's playing time, stopped inside it, counts the overrun as a stall`() {
        // One 500 ms chunk whose write is still blocked at 1,000 ms: the output stalled for 500 ms.
        pipeline.chunks = listOf(0L to 24_000)
        stopsInside(write = 1, atMs = 1_000)

        assertEquals(Triple("u1", false, Stalls(1, 500)), stopped.first())
    }

    // PR #43 round 4 (Sonnet r3 1): stopped inside its first write, the reply had audio on the track and the counter
    // counted it: no stall seen is 0, not "not counted" (the contract keeps null for a count the phone didn't make).
    @Test fun `a reply stopped inside its first write, while it plays, reports no stall rather than none counted`() {
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000)
        stopsInside(write = 1, atMs = 200)

        assertEquals(Triple("u1", false, Stalls(0, 0)), stopped.first())
    }

    // T-351 (Codex, CodeRabbit on #43): a stall under way when the reply ends counts as far as it went, also when
    // the reply ends because synthesis threw, not only when it is stopped.
    @Test fun `a reply whose synthesis throws in a stall reports the stall up to the failure`() {
        // One 500 ms chunk; synthesis throws at 1,300 ms, 800 ms after the queue ran dry.
        pipeline.chunks = listOf(0L to 24_000)
        pipeline.throwsAt = 1_300

        speak()

        assertTrue(playbackEnded.await(10, TimeUnit.SECONDS))
        assertEquals(Triple("u1", false, Stalls(1, 800)), stopped.single())
    }

    // T-351 (CodeRabbit on #43): a stop reads the stalls as they were when it stopped. A chunk that arrives while the
    // stop is being reported, from a callback that had already found its reply current, isn't counted in them.
    @Test fun `a chunk that arrives while a stop is reported is not in that stop's stalls`() {
        // 500 ms chunks; the second arrives at 800 ms, 300 ms after the first played out. The stop comes at 600 ms,
        // 100 ms into that stall, just after the second chunk's callback found the reply still playing.
        pipeline.chunks = listOf(0L to 24_000, 800L to 24_000)
        val synthArmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val passedCheck = CountDownLatch(1)
        val stopSampled = CountDownLatch(1)
        val chunkIn = CountDownLatch(1)
        var base = 0L
        var writes = 0
        val stopThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        pipeline.beforeChunk = { i -> if (i == 1) synthArmed.set(true) }
        track.inWrite = {
            writes++
            if (writes == 1) base = now.get()
            if (writes == 2) chunkIn.countDown()
        }
        clockHook = {
            when {
                Thread.currentThread() === stopThread.get() -> {
                    stopSampled.countDown()
                    // The chunk's callback goes on meanwhile; given a second to count its chunk, if it can.
                    chunkIn.await(1, TimeUnit.SECONDS)
                    base + 600
                }
                synthArmed.getAndSet(false) -> {
                    // The second chunk's callback: past its check that the reply is current, at its arrival time.
                    passedCheck.countDown()
                    stopSampled.await(5, TimeUnit.SECONDS)
                    null
                }
                else -> null
            }
        }
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "A reply.", "")
        assertTrue("the second chunk's callback found the reply current", passedCheck.await(5, TimeUnit.SECONDS))
        Thread { voice.stopPlayback() }.also { stopThread.set(it); it.start() }
        assertTrue("the stop was reported", playbackEnded.await(5, TimeUnit.SECONDS))

        assertEquals(Triple("u1", false, Stalls(1, 100)), stopped.first())
    }

    // T-351 (CodeRabbit on #43): a reply replaced before it began must not leave its counter in place of the reply
    // that replaced it, whose stop would then report no stalls counted.
    @Test fun `a reply replaced before it began leaves the stalls of the reply that replaced it`() {
        pipeline.chunks = listOf(0L to 24_000, 300L to 24_000)
        val u1Held = CountDownLatch(1)
        val u1MayGo = CountDownLatch(1)
        val u1Gone = CountDownLatch(1)
        val u2Writing = CountDownLatch(1)
        val u2MayGo = CountDownLatch(1)
        focusHook = { id ->
            if (id == "u1") {
                u1Held.countDown()
                u1MayGo.await(5, TimeUnit.SECONDS)
            }
        }
        track.inWrite = {
            u2Writing.countDown()
            u2MayGo.await(5, TimeUnit.SECONDS)
        }
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "A reply.", "")
        assertTrue("u1 reached its focus request", u1Held.await(5, TimeUnit.SECONDS))
        voice.speak("u2", "Another reply.", "")
        assertTrue("u2 is playing", u2Writing.await(5, TimeUnit.SECONDS))
        // u1 goes on now, and gives up at its focus request: u2 has the call.
        Thread { u1MayGo.countDown(); Thread.sleep(300); u1Gone.countDown() }.start()
        assertTrue(u1Gone.await(5, TimeUnit.SECONDS))
        val stops = stopped.size
        Thread { voice.stopPlayback() }.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (stopped.size == stops && System.currentTimeMillis() < deadline) Thread.sleep(10)
        u2MayGo.countDown()

        assertEquals("u2's stop reports what its counter counted", Triple("u2", false, Stalls(0, 0)), stopped.last())
    }

    /** Speak, and stop the reply at [atMs] after its start: inside write number [write], or (null) in the drain. */
    private fun stopsInside(write: Int?, atMs: Long) {
        val there = CountDownLatch(1)
        val mayGoOn = CountDownLatch(1)
        var base = 0L
        var writes = 0
        val hold = {
            now.set(base + atMs)
            there.countDown()
            mayGoOn.await(5, TimeUnit.SECONDS)
            Unit
        }
        track.inWrite = {
            writes++
            if (writes == 1) base = now.get()
            if (writes == write) hold()
        }
        if (write == null) track.inDrain = hold
        assertTrue(voice.adopt(pipeline))
        voice.speak("u1", "A reply.", "")
        assertTrue("the reply reached the stop point", there.await(5, TimeUnit.SECONDS))
        Thread { voice.stopPlayback() }.start()
        assertTrue("the stop was reported", playbackEnded.await(5, TimeUnit.SECONDS))
        mayGoOn.countDown()
    }
}
