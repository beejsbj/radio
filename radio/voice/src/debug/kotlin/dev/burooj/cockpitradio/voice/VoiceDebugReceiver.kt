package dev.burooj.cockpitradio.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug-only broadcast receiver for triggering voice round-trips from `adb shell am broadcast`.
 * Gated on `android.permission.DUMP` so only adb shell can invoke it.
 */
class VoiceDebugReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            ACTION_DOWNLOAD -> VoiceDebugHarness.startDownload(context, intent.getBooleanExtra("allow_metered", false))
            ACTION_START -> {
                SpeechLevel.defaultMaxGain = intent.getFloatExtra("max_gain", 30f)
                VoiceDebugHarness.startRoundTrip(
                    context,
                    writeReport = intent.getBooleanExtra("write_report", false),
                    useVoiceComm = intent.getBooleanExtra("use_voice_comm", false),
                    replyMode = intent.getStringExtra("reply_mode") ?: "echo",
                )
            }
            ACTION_SPEAK -> VoiceDebugHarness.speakOnce(context, intent.getStringExtra("text") ?: "Hello from Radio.")
            ACTION_STOP -> VoiceDebugHarness.stop(context)
        }
    }

    companion object {
        const val ACTION_DOWNLOAD = "dev.burooj.cockpitradio.voice.DEBUG_DOWNLOAD"
        const val ACTION_START = "dev.burooj.cockpitradio.voice.DEBUG_START"
        const val ACTION_STOP = "dev.burooj.cockpitradio.voice.DEBUG_STOP"
        const val ACTION_SPEAK = "dev.burooj.cockpitradio.voice.DEBUG_SPEAK"
    }
}
