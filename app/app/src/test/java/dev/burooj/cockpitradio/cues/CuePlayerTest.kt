package dev.burooj.cockpitradio.cues

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** The cue player gives back what it takes, and doesn't play a cue that was stopped while it was getting ready. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CuePlayerTest {
    private val audio: AudioManager get() = RuntimeEnvironment.getApplication().getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val clip = Clip(48_000, ShortArray(4_800))

    private fun realTrack(c: Clip) = AudioTrack.Builder()
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(c.sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(c.samples.size * 2)
        .build()

    @Test
    fun `audio focus is given back when the track can't be built, and the next cue still plays`() {
        val builds = AtomicInteger()
        val player = CuePlayer(audio, { false }) { c -> if (builds.getAndIncrement() == 0) error("no audio output") else realTrack(c) }
        player.setClips(mapOf("done" to clip))

        player.play("done", "first", System.nanoTime())
        player.awaitIdle(2_000)

        assertNotNull("focus was abandoned", shadowOf(audio).lastAbandonedAudioFocusRequest)
        assertEquals("the failed cue wrote nothing", 0, player.started.get())

        player.play("done", "second", System.nanoTime())
        player.awaitIdle(3_000)
        assertEquals("the worker survived", 1, player.started.get())
        player.close()
    }

    @Test
    fun `a cue stopped while its track was being built never starts`() {
        lateinit var player: CuePlayer
        // stop() lands after the player read the generation and before it holds the track.
        player = CuePlayer(audio, { false }) { c -> player.stop(); realTrack(c) }
        player.setClips(mapOf("done" to clip))

        player.play("done", "stopped", System.nanoTime())
        player.awaitIdle(2_000)

        assertEquals(0, player.started.get())
        assertNotNull("focus was still given back", shadowOf(audio).lastAbandonedAudioFocusRequest)
        player.close()
    }
}
