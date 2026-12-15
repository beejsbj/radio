package dev.burooj.cockpitradio.wake

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Debug builds only (T-293's device recipes): Radio's own wake notification, seen without the notification shade.
 * `getActiveNotifications()` answers with this app's notifications only, so nothing of Burooj's other apps is read.
 *
 *     adb shell am broadcast -n dev.burooj.cockpitradio/.wake.DebugWakeNotificationReceiver --es nonce <n>
 *     ... --es do dismiss   # deliver the notification's delete intent, as Android does after a real swipe
 *     ... --es do key       # its key, for `cmd notification snooze`
 *
 * `dismiss` does not remove the notification. Android refuses an app's own cancel of a running foreground service's
 * notification (#29, Opus), and only System UI removes it on a real finger swipe, which is `proof: human`. What it
 * proves is the half Radio owns: the delete intent reaches the running wake service, and the service posts its
 * notification again.
 *
 * Each line (tag RadioWakeProbe) is booleans and ids only, and ends with the caller's nonce, so a recipe never
 * reads an older line:
 *  - `wake-notification shown=<bool> listening=<bool> running=<bool> instance=<id|none> nonce=<n>`
 *  - `wake-notification-dismissed sent=<bool> reposted=<bool> shown=<bool> listening=<bool> nonce=<n>`
 *  - `wake-notification-key=<key> nonce=<n>`
 *
 * `instance` is the running WakeService's identity hash: the same value before Off and after Always on means the
 * same instance. It is exported only here, behind DUMP, which only the shell holds.
 */
class DebugWakeNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val nonce = intent.getStringExtra("nonce")?.takeIf { NONCE.matches(it) } ?: "none"
        when (intent.getStringExtra("do")) {
            "dismiss" -> {
                val before = WakeService.reposts.get()
                val sent = own(context)?.notification?.deleteIntent?.let { runCatching { it.send() }.isSuccess } ?: false
                // The delete intent is a broadcast of its own: give the service a moment to answer it.
                val pending: PendingResult? = goAsync()
                Handler(Looper.getMainLooper()).postDelayed({
                    val reposted = WakeService.reposts.get() > before
                    Log.i(TAG, "wake-notification-dismissed sent=$sent reposted=$reposted ${state(own(context))} nonce=$nonce")
                    pending?.finish()
                }, ANSWER_MS)
            }
            "key" -> Log.i(TAG, "wake-notification-key=${own(context)?.key} nonce=$nonce")
            else -> {
                val service = WakeService.running
                val instance = service?.let { Integer.toHexString(System.identityHashCode(it)) } ?: "none"
                Log.i(TAG, "wake-notification ${state(own(context))} running=${service != null} instance=$instance nonce=$nonce")
            }
        }
    }

    private fun own(context: Context): StatusBarNotification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull { it.id == QuickStart.NOTIFICATION_ID }

    private fun state(own: StatusBarNotification?): String {
        val text = own?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        return "shown=${own != null} listening=${text == WakeService.LISTENING}"
    }

    private companion object {
        const val TAG = "RadioWakeProbe"
        const val ANSWER_MS = 1_000L
        val NONCE = Regex("[A-Za-z0-9-]{1,40}")
    }
}
