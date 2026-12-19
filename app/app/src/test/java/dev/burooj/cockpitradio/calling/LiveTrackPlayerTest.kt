package dev.burooj.cockpitradio.calling

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    @Test fun `a write that plays is not a failure`() {
        val track = FailingTrack(result = 4)
        val player = LiveTrackPlayer(newTrack = { track })

        player.write(byteArrayOf(1, 2, 3, 4))

        assertEquals(1, track.writes)
    }

    /** A real track whose writes answer [result]: by default, the output is gone. */
    private class FailingTrack(private val result: Int = AudioTrack.ERROR_DEAD_OBJECT) : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(LiveProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        4096, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        var writes = 0
        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            writes++
            return result
        }
    }
}
