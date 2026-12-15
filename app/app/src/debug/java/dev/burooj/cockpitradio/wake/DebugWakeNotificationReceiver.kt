package dev.burooj.cockpitradio.wake

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug builds only (T-293's device recipes): Radio's own wake notification, seen without the notification shade.
 * `getActiveNotifications()` answers with this app's notifications only, so nothing of Burooj's other apps is read.
 *
 *     adb shell am broadcast -n dev.burooj.cockpitradio/.wake.DebugWakeNotificationReceiver -a dev.burooj.cockpitradio.action.WAKE_NOTIFICATION
 *     ... --es do swipe    # what a swipe does: the notification goes, and its delete intent is sent
 *     ... --es do key      # its key, for `cmd notification snooze`
 *
 * It logs (tag RadioWakeProbe) `wake-notification-shown=<bool> listening=<bool>`, `wake-notification-swiped=<bool>`
 * or `wake-notification-key=<key>`, and nothing else. Exported only here, behind DUMP, which only the shell holds.
 */
class DebugWakeNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val own = manager.activeNotifications.firstOrNull { it.id == QuickStart.NOTIFICATION_ID }
        when (intent.getStringExtra("do")) {
            "swipe" -> {
                if (own != null) {
                    manager.cancel(QuickStart.NOTIFICATION_ID)
                    own.notification.deleteIntent?.send()
                }
                Log.i(TAG, "wake-notification-swiped=${own != null}")
            }
            "key" -> Log.i(TAG, "wake-notification-key=${own?.key}")
            else -> {
                val text = own?.notification?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
                Log.i(TAG, "wake-notification-shown=${own != null} listening=${text == "Listening for wake phrases"}")
            }
        }
    }

    private companion object {
        const val TAG = "RadioWakeProbe"
    }
}
