package dev.burooj.cockpitradio.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * T-231: a call plays silence from the moment a reply arrives until its first audio, because on the
 * S23+ a locked call renders on the little cores until it is playing audio. That placement is
 * Samsung's and is measured on the phone (docs/research/2026-12-13-locked-speech-speed.md); these
 * tests hold the app's side of it: calls prime by default, and the primer plays until it is closed.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class OutputPrimerTest {
    private val media = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    @Test fun `a call primes the output for every reply by default`() {
        assertTrue("calls must start the output before the first sentence renders", SpeechTuning().primeOutput)
    }

    @Test fun `the primer writes silence until it is closed, then stops`() {
        val primer = OutputPrimer(media)
        val deadline = System.currentTimeMillis() + 2_000
        while (primer.framesWritten == 0L && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("it plays silence as soon as it exists", primer.framesWritten > 0)

        primer.close()
        val atClose = primer.framesWritten
        Thread.sleep(50)
        assertEquals("nothing is written after close", atClose, primer.framesWritten)
        primer.close() // closing twice is harmless
    }

    // Hydrogen's review of PR #8: close() must not free the track under the writer, and two closes
    // at once (the reply's own and a stop from another thread) must both leave it stopped.

    @Test fun `close never releases the track while a write is still running`() {
        val writeMayReturn = CountDownLatch(1)
        val track = FakeTrack(media).apply { holdWrite = writeMayReturn }
        val primer = OutputPrimer(media) { track }
        assertTrue("the writer is inside write()", track.writing.await(2, TimeUnit.SECONDS))

        primer.close()
        assertFalse(
            "the track was released while the writer was still inside write()",
            track.released.await(300, TimeUnit.MILLISECONDS),
        )
        writeMayReturn.countDown()
        assertTrue("the track is released once the writer is done", track.released.await(2, TimeUnit.SECONDS))
        assertTrue(
            "release comes after the last write returned",
            track.events.lastIndexOf("wrote") < track.events.indexOf("release"),
        )
    }

    // Sonnet's review of PR #8: close() runs on the reply's first-audio path, so it must not wait
    // for the writer.
    @Test fun `close returns at once even while the writer is inside write`() {
        val writeMayReturn = CountDownLatch(1)
        val track = FakeTrack(media).apply { holdWrite = writeMayReturn }
        val primer = OutputPrimer(media) { track }
        assertTrue("the writer is inside write()", track.writing.await(2, TimeUnit.SECONDS))

        val startedAt = System.nanoTime()
        primer.close()
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        writeMayReturn.countDown()
        assertTrue("close() took $tookMs ms, waiting on the writer; the first audio waits with it", tookMs < 50)
        assertTrue("the track was stopped", "pause" in track.events)
    }

    @Test fun `a second close waits until the first has stopped the track`() {
        val pauseMayReturn = CountDownLatch(1)
        val track = FakeTrack(media).apply { holdPause = pauseMayReturn }
        val primer = OutputPrimer(media) { track }
        assertTrue("the writer is running", track.writing.await(2, TimeUnit.SECONDS))

        val first = thread { primer.close() }
        val deadline = System.currentTimeMillis() + 2_000
        while ("pause" !in track.events && System.currentTimeMillis() < deadline) Thread.sleep(2)
        assertTrue("the first close is stopping the track", "pause" in track.events)

        val secondReturned = CountDownLatch(1)
        thread { primer.close(); secondReturned.countDown() }
        assertFalse(
            "a second close() returned while the first was still stopping the track",
            secondReturned.await(300, TimeUnit.MILLISECONDS),
        )
        pauseMayReturn.countDown()
        assertTrue("both closes return", secondReturned.await(2, TimeUnit.SECONDS))
        first.join(2_000)
        assertTrue("the track is released", track.released.await(2, TimeUnit.SECONDS))
        assertEquals("paused once", 1, track.events.count { it == "pause" })
        assertEquals("released once", 1, track.events.count { it == "release" })
    }

    /** A track that records what the primer does to it, and can hold a write or a pause. */
    private class FakeTrack(attributes: AudioAttributes) : AudioTrack(
        attributes,
        AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(24_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build(),
        4_096,
        AudioTrack.MODE_STREAM,
        AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        val events = CopyOnWriteArrayList<String>()
        val writing = CountDownLatch(1)
        val released = CountDownLatch(1)
        @Volatile var holdWrite: CountDownLatch? = null
        @Volatile var holdPause: CountDownLatch? = null

        override fun play() { events += "play" }

        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            events += "write"
            writing.countDown()
            holdWrite?.await(5, TimeUnit.SECONDS)
            Thread.sleep(2)
            events += "wrote"
            return sizeInBytes
        }

        override fun pause() {
            events += "pause"
            holdPause?.await(5, TimeUnit.SECONDS)
        }

        override fun flush() { events += "flush" }

        override fun release() {
            events += "release"
            released.countDown()
        }
    }
}
