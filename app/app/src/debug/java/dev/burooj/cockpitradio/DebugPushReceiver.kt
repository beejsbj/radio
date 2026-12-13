package dev.burooj.cockpitradio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.burooj.cockpitradio.push.PushHandler
import dev.burooj.cockpitradio.push.PushRegistrationWork
import dev.burooj.cockpitradio.push.PushSettings
import dev.burooj.cockpitradio.push.PushSetup
import dev.burooj.cockpitradio.push.ReplyNotifier

/**
 * Debug builds only (T-221's phone proofs): drive the push path from a shell, with no screen.
 *
 *     adb shell am broadcast -n dev.burooj.cockpitradio/.DebugPushReceiver -a dev.burooj.cockpitradio.action.PUSH_SET_QUIET --ez quiet true
 *     adb shell am broadcast -n dev.burooj.cockpitradio/.DebugPushReceiver -a dev.burooj.cockpitradio.action.PUSH_REGISTER
 *     adb shell am broadcast -n dev.burooj.cockpitradio/.DebugPushReceiver -a dev.burooj.cockpitradio.action.PUSH_STATUS
 *
 * PUSH_REGISTER chooses the ntfy app and asks it for an address (what the setup screen's "Use ntfy"
 * does); PUSH_STATUS logs what Radio knows, with the address's host only (the topic is the secret).
 * Like [DebugQueueReceiver], exported only in the debug manifest and guarded by DUMP.
 */
class DebugPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = PushSettings(context)
        when (intent.action) {
            ACTION_SET_QUIET -> {
                settings.quiet = intent.getBooleanExtra("quiet", true)
                ReplyNotifier(context).ensureChannels()
                Log.i(TAG, "Silent notifications: ${settings.quiet}")
            }
            ACTION_REGISTER -> {
                PushSetup.useNtfy(context)
                Log.i(TAG, "Chose the ntfy app and asked it for an address")
            }
            ACTION_STATUS -> {
                val host = settings.endpoint?.substringAfter("://")?.substringBefore('/')
                Log.i(TAG, "Status: quiet=${settings.quiet} endpointHost=$host registered=${settings.endpoint != null && settings.registered} keys=${settings.p256dh != null && settings.auth != null} problem=${settings.registrationProblem}")
            }
            ACTION_REREGISTER -> {
                settings.owe()
                PushRegistrationWork.schedule(context)
                Log.i(TAG, "Asked the backend to register the push address again")
            }
            ACTION_FAKE -> {
                // A push as the ntfy app would hand it over, without ntfy: for the phone-locked check of notification drawing.
                val shown = PushHandler.handle(context, (intent.getStringExtra("payload") ?: return).toByteArray())
                Log.i(TAG, "Fake push shown: $shown")
            }
        }
    }

    private companion object {
        const val TAG = "CockpitRadioDebug"
        const val ACTION_SET_QUIET = "dev.burooj.cockpitradio.action.PUSH_SET_QUIET"
        const val ACTION_REGISTER = "dev.burooj.cockpitradio.action.PUSH_REGISTER"
        const val ACTION_STATUS = "dev.burooj.cockpitradio.action.PUSH_STATUS"
        const val ACTION_REREGISTER = "dev.burooj.cockpitradio.action.PUSH_REREGISTER"
        const val ACTION_FAKE = "dev.burooj.cockpitradio.action.PUSH_FAKE"
    }
}
