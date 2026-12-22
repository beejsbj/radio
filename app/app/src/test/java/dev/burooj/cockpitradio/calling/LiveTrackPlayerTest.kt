package dev.burooj.cockpitradio.calling

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The live voice's player (T-225) over a real track, under Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveTrackPlayerTest {
    @Test fun `a write the audio output refuses fails, so an unheard reply never counts as answered`() {
        // T-343 (Codex on #36, at 68000105): a negative AudioTrack.write was ignored, so the session still reported the
        // voice speaking and then its words. Throwing sends it down the session's player-failed path: a refusal.
        val player = LiveTrackPlayer(newTrack = { FailingTrack() })

        assertThrows(IllegalStateException::class.java) { player.write(byteArrayOf(1, 2, 3, 4)) }
    }

    @Test fun aCancelledFrameCannotRestartTheStoppedTrack() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        player.write(byteArrayOf(1, 2, 3, 4))
        player.stop()
        player.write(byteArrayOf(5, 6, 7, 8)) { false }
        assertEquals(1, track.writes)
        assertEquals(AudioTrack.PLAYSTATE_STOPPED, track.playState)
    }

    @Test fun `a zero or partial write cannot count as a spoken question`() {
        for (accepted in 0..3) {
            val player = LiveTrackPlayer(newTrack = { FailingTrack(accepted) })
            assertThrows("accepted=$accepted", IllegalStateException::class.java) {
                player.write(byteArrayOf(1, 2, 3, 4))
            }
        }
    }

    @Test fun `empty or incomplete PCM16 frames never reach the track`() {
        val track = FailingTrack(result = 3)
        val player = LiveTrackPlayer(newTrack = { track })
        for (size in listOf(0, 1, 3)) {
            assertThrows(IllegalStateException::class.java) { player.write(ByteArray(size)) }
        }
        assertEquals(0, track.writes)
    }

    @Test fun `the drain deadline cannot stand in for the last frame`() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        player.write(ByteArray(4))
        player.write(ByteArray(4))
        track.played = 3
        assertThrows(IllegalStateException::class.java) { player.drain() }
    }

    @Test fun `a track that stops before the last frame fails the reply`() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        player.write(ByteArray(4))
        track.stateForPlayback = AudioTrack.PLAYSTATE_STOPPED
        assertThrows(IllegalStateException::class.java) { player.drain() }
    }

    @Test fun `a stopped write leaves no frames owed by the next reply`() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        track.duringWrite = { player.stop() }
        player.write(ByteArray(4))
        track.duringWrite = null
        player.write(ByteArray(4))
        track.played = 2
        player.drain()
        assertEquals(2, track.writes)
    }

    @Test fun aStopAfterTheLastFrameStillFinishesTheDrain() = stopDuringDrain(played = 2)
    @Test fun aStopBeforeTheLastFrameFailsTheDrain() = stopDuringDrain(played = 1)

    private fun stopDuringDrain(played: Int) {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        player.write(ByteArray(4))
        track.pollTime = Duration.ZERO
        track.duringPoll = {
            track.duringPoll = null
            track.played = played
            player.stop()
        }
        if (played == 2) player.drain() else assertThrows(IllegalStateException::class.java) { player.drain() }
    }

    @Test fun phoneHoldAfterFrameAdmissionWaitsForResume() = holdBeforeWrite(stop = false)
    @Test fun stopDuringPhoneHoldDiscardsTheAdmittedFrame() = holdBeforeWrite(stop = true)

    private fun holdBeforeWrite(stop: Boolean) {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        val current = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val announced = AtomicBoolean(false)
        track.duringWrite = { assertTrue(announced.get()) }
        // The session already admitted the frame. The phone wins the track lock.
        player.phoneHold(true)
        val pending = FutureTask {
            player.write(ByteArray(4), beforeWrite = { announced.set(true) }) {
                entered.countDown()
                current.get()
            }
        }
        Thread(pending).start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(0, track.writes)
            assertEquals(false, announced.get())
            if (stop) {
                current.set(false)
                player.stop()
            } else player.phoneHold(false)
            pending.get(3, TimeUnit.SECONDS)
            assertEquals(if (stop) 0 else 1, track.writes)
            assertEquals(!stop, announced.get())
        } finally {
            player.phoneHold(false)
            player.close()
        }
    }

    @Test fun phoneHoldPauseFailureCannotLetTheTailCertifyAQuestion() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        player.write(ByteArray(4))
        track.failPause = true
        player.phoneHold(true)
        player.phoneHold(false)
        assertThrows(IllegalStateException::class.java) { player.write(ByteArray(4)) }
        assertEquals(1, track.writes)
    }

    @Test fun phoneHoldPausesABufferedReplyAndResumesWithoutReplayingIt() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })
        player.write(ByteArray(4))
        player.phoneHold(true)
        player.phoneHold(true)
        assertEquals(AudioTrack.PLAYSTATE_PAUSED, track.playState)
        player.phoneHold(false)
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
        track.played = 2
        player.drain()
        assertEquals(1, track.writes)
    }

    @Test fun `the full head count across writes finishes the reply`() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })

        player.write(byteArrayOf(1, 2, 3, 4))
        player.write(byteArrayOf(5, 6, 7, 8))
        track.played = 4
        player.drain()

        assertEquals(2, track.writes)
    }

    /** A real track whose writes answer [result]: by default, the output is gone. */
    private class FailingTrack(private val result: Int = AudioTrack.ERROR_DEAD_OBJECT) : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(LiveProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        4096, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        var writes = 0
        var played = 0
        var stateForPlayback: Int? = null
        var duringWrite: (() -> Unit)? = null
        var failPause = false
        var pollTime: Duration = Duration.ofSeconds(1)
        var duringPoll: (() -> Unit)? = null
        override fun pause() {
            check(!failPause)
            super.pause()
        }
        override fun getPlayState(): Int = stateForPlayback ?: super.getPlayState()
        override fun getPlaybackHeadPosition(): Int {
            // Advance the simulated clock beyond the four-frame deadline without a real wait.
            ShadowSystemClock.advanceBy(pollTime)
            return played.also { duringPoll?.invoke() }
        }
        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            writes++
            duringWrite?.invoke()
            return result
        }
    }
}
