package dev.burooj.cockpitradio.calling

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock

/**
 * Plays the live voice's reply (T-225) through the call's audio, as the bots' replies are played: a streaming
 * track, made when the first reply arrives and kept for the call.
 *
 * LiveSession owns focus for the current reply. A navigation prompt can arrive before the first write.
 */
class LiveTrackPlayer(
    attributes: AudioAttributes = CallAudio.PLAYBACK,
    private val newTrack: () -> AudioTrack = { streamingTrack(attributes) },
) : LivePlayer {
    private val lock = Object()
    private var held = false
    private var ducked = false
    private var interrupted = false
    private var track: AudioTrack? = null
    /** Frames owed by this reply, including the current blocking write. */
    private var frames = 0L
    /** The last stop came after the final frame, before the drain could see it. */
    private var playedOut = false

    override fun write(pcm16: ByteArray, beforeWrite: () -> Unit, current: () -> Boolean) {
        check(pcm16.isNotEmpty() && pcm16.size % 2 == 0) { "invalid live PCM16 frame" }
        val t = synchronized(lock) {
            // The phone can take the track after the session admits a frame. Stop changes
            // the generation and wakes this wait even when the phone still holds audio.
            while (held && !interrupted && current()) lock.wait()
            if (!current()) return
            check(!interrupted) { "phone interrupted a live write" }
            val t = track ?: newTrack().also { track = it }
            if (frames == 0L) {
                if (ducked) t.setVolume(DUCKED_VOLUME)
                t.play()
            }
            else check(t.playState == AudioTrack.PLAYSTATE_PLAYING) { "live playback stopped during a reply" }
            // Stop can reset the track during write. A late return must not add frames to the next reply.
            frames += pcm16.size / 2
            t
        }
        if (!current()) return
        beforeWrite()
        if (!current()) return
        val written = t.write(pcm16, 0, pcm16.size)
        // LiveSession rejects the reply on failure and ignores errors from an intentional interruption.
        check(written == pcm16.size) { "incomplete live audio write ($written of ${pcm16.size})" }
    }

    override fun drain() {
        val (t, written) = synchronized(lock) { checkNotNull(track) to frames }
        check(written > 0) { "no live frames to drain" }
        // A deadline bounds the wait. Only the playback head can confirm the whole question played.
        var deadline = SystemClock.elapsedRealtime() + written * 1_000 / LiveProtocol.SAMPLE_RATE + DRAIN_MARGIN_MS
        while (true) {
            val played = synchronized(lock) {
                if (held) {
                    val since = SystemClock.elapsedRealtime()
                    while (held && frames > 0) lock.wait()
                    deadline += SystemClock.elapsedRealtime() - since
                }
                if (frames == 0L && playedOut) return
                check(!interrupted && t.playState == AudioTrack.PLAYSTATE_PLAYING) { "live playback stopped before drain" }
                t.playbackHeadPosition.toLong() and 0xffffffffL
            }
            if (played == written) break
            check(played < written && SystemClock.elapsedRealtime() < deadline) { "live playback did not drain" }
            Thread.sleep(POLL_MS)
        }
        reset()
    }

    override fun duck(quiet: Boolean) = synchronized(lock) {
        if (ducked == quiet) return
        ducked = quiet
        track?.let { runCatching { it.setVolume(if (quiet) DUCKED_VOLUME else 1f) } }
        Unit
    }

    override fun phoneHold(held: Boolean) = synchronized(lock) {
        if (this.held == held) return
        this.held = held
        if (frames > 0) {
            // A failed pause or resume invalidates the drain. Do not count unheard audio.
            runCatching { if (held) track?.pause() else track?.play() }.onFailure {
                interrupted = true
                reset()
            }
        }
        if (!held) lock.notifyAll()
    }

    override fun stop() = reset()

    override fun close() {
        val t = synchronized(lock) { track.also { track = null; frames = 0 } } ?: return
        runCatching { t.pause(); t.flush() }
        t.release()
    }

    /** Stop the track and drop what's left; the next reply starts it again from nothing. */
    private fun reset() = synchronized(lock) {
        track?.let {
            if (frames > 0) playedOut = runCatching { it.playbackHeadPosition.toLong() and 0xffffffffL }.getOrNull() == frames
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.stop() }
        }
        frames = 0
        lock.notifyAll()
    }

    private companion object {
        const val DUCKED_VOLUME = 0.2f // Same level as VoiceFront.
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
