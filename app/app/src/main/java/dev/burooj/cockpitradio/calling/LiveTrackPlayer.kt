package dev.burooj.cockpitradio.calling

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock

/**
 * Plays the live voice's reply (T-225) through the call's audio, as the bots' replies are played: a streaming
 * track, made when the first reply arrives and kept for the call.
 *
 * shortcut: the track asks for no audio focus of its own (the call's replies do, per utterance in VoiceFront),
 * so music isn't ducked under the live voice; upgrade once the device proof hears whether it matters.
 */
class LiveTrackPlayer(
    attributes: AudioAttributes = CallAudio.PLAYBACK,
    private val newTrack: () -> AudioTrack = { streamingTrack(attributes) },
) : LivePlayer {
    private val lock = Any()
    private var track: AudioTrack? = null
    /** Frames written since the track last started. */
    private var frames = 0L

    override fun write(pcm16: ByteArray, current: () -> Boolean) {
        val t = synchronized(lock) {
            // Check under the same lock as stop and play. Keep the blocking write outside.
            if (!current()) return
            val t = track ?: newTrack().also { track = it }
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
            t
        }
        val written = t.write(pcm16, 0, pcm16.size)
        // A negative result: the output is gone (ERROR_DEAD_OBJECT and the like). Throwing ends live mode through the
        // session's player-failed path, so a reply nobody heard never counts as answered (T-343), as in VoiceFront.
        check(written >= 0) { "the live voice's audio write failed ($written)" }
        if (written > 0) synchronized(lock) { frames += written / 2 }
    }

    override fun drain() {
        val (t, written) = synchronized(lock) { (track ?: return) to frames }
        // Never wait longer than what was written could take to play.
        val deadline = SystemClock.elapsedRealtime() + written * 1_000 / LiveProtocol.SAMPLE_RATE + DRAIN_MARGIN_MS
        while (t.playState == AudioTrack.PLAYSTATE_PLAYING &&
            (t.playbackHeadPosition.toLong() and 0xffffffffL) < written &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            Thread.sleep(POLL_MS)
        }
        reset()
    }

    override fun stop() = reset()

    override fun close() {
        val t = synchronized(lock) { track.also { track = null; frames = 0 } } ?: return
        runCatching { t.pause(); t.flush() }
        t.release()
    }

    /** Stop the track and drop what's left; the next reply starts it again from nothing. */
    private fun reset() = synchronized(lock) {
        track?.let { runCatching { it.pause(); it.flush(); it.stop() } }
        frames = 0
    }

    private companion object {
        const val DRAIN_MARGIN_MS = 500L
        const val POLL_MS = 40L

        fun streamingTrack(attributes: AudioAttributes): AudioTrack {
            val min = AudioTrack.getMinBufferSize(LiveProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            return AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(LiveProtocol.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(min * 4)
                .build()
        }
    }
}
