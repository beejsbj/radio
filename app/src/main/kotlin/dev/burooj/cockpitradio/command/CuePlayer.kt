package dev.burooj.cockpitradio.command

import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log

/** B14: Quiet short soft tones for visible actions (done / failed) instead of narrating everything. */
class CuePlayer : FeedbackCue {
    private val generator: ToneGenerator? by lazy {
        runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 28) }.getOrNull()
    }

    override fun play(kind: CueKind) {
        val gen = generator ?: return
        val (tone, durationMs) =
            when (kind) {
                CueKind.DONE -> ToneGenerator.TONE_PROP_BEEP to 70
                CueKind.FAILED -> ToneGenerator.TONE_PROP_NACK to 120
            }
        runCatching { gen.startTone(tone, durationMs) }
            .onFailure { Log.d(TAG, "cue skipped: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val TAG = "CuePlayer"
    }
}
