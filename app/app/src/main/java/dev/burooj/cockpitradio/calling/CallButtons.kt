package dev.burooj.cockpitradio.calling

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.KeyEvent
import androidx.core.content.IntentCompat

/**
 * A headset's button during a call (T-273): a press of the hook button, or of play-pause, hangs up,
 * as it does a phone call. A media session, live only while the call is open, is how Android hands
 * Radio the press. Other keys are left alone.
 *
 * Not covered: the call button of a Bluetooth headset on its call channel (HFP), which Android sends to
 * Telecom, not to a media session. That needs Radio's calls registered with Telecom
 * (docs/research/2026-12-14-real-call-mode.md).
 */
class CallButtons(context: Context, private val hangUp: () -> Unit) : AutoCloseable {
    private var closed = false

    internal val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            if (closed) return false
            val key = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
            if (key.keyCode !in HANG_UP_KEYS) return false
            // One press is a down, its repeats while held, and an up: it hangs up once.
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) hangUp()
            return true
        }
    }

    private val session = MediaSession(context, "RadioCall").apply {
        setCallback(callback)
        setPlaybackToLocal(CallAudio.PLAYBACK)
        setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        isActive = true
    }

    val active: Boolean get() = !closed && session.isActive

    override fun close() {
        if (closed) return
        closed = true
        session.isActive = false
        session.release()
    }

    private companion object {
        val HANG_UP_KEYS = setOf(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    }
}
