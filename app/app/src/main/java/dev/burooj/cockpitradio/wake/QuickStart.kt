package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.calling.Source

/**
 * The lock-screen way in (T-220; spec user story 6): a quiet notification, public on the lock screen,
 * with one button, "Start call", that starts a call with the default bot. Pressing it is a notification
 * interaction, which Android lets start a microphone service from the background, so it works with Radio
 * closed. The action requires authentication (`setAuthenticationRequired(true)`): on a locked phone Android
 * shows the keyguard first, so nobody who merely picks the phone up can open the microphone from the lock
 * screen. (Left unset, Android decides, which is no promise: PR #37 round 2.)
 *
 * It is the same notification as [WakeService]'s: while that service runs it carries the service's
 * status ("Listening for wake phrases"), and otherwise it is posted plain. One id, so one notification.
 * Wake listening never runs without it ([blockedReason]): blocking it, from the long-press or the "Quick start"
 * channel in settings, stops wake listening at once ([WakeService] hears Android's block broadcast), and the Feel
 * page says why. Swiping it away (Android 14 and later allows it) while wake listening runs does not stop anything:
 * its delete intent ([QuickStartReceiver.ACTION_DISMISSED]) puts it back. With nothing listening the swipe stands.
 */
object QuickStart {
    private const val CHANNEL = "quick_start"
    const val NOTIFICATION_ID = 22

    fun notification(context: Context, status: String): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Quick start", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "A button on the lock screen and in the shade that starts a call."
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(false)
                },
            )
        }
        val start = PendingIntent.getForegroundService(
            context, 2,
            CallService.startIntent(context, CallService.DEFAULT_BOT, "Otto", voice = null, source = Source.Notification),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // From Android 14 an ongoing notification can be swiped away; listening must not go on unseen, so it comes back.
        val dismissed = PendingIntent.getBroadcast(
            context, 4, Intent(context, QuickStartReceiver::class.java).setAction(QuickStartReceiver.ACTION_DISMISSED),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            context, 3, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle("Cockpit Radio")
            .setContentText(status)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .setDeleteIntent(dismissed)
            .addAction(NotificationCompat.Action.Builder(0, "Start call", start).setAuthenticationRequired(true).build())
            .build()
    }

    /** Post the plain notification, when notifications are allowed. For when [WakeService] isn't there to hold it. */
    fun post(context: Context) {
        val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(context, "Ready"))
    }

    /**
     * Why wake listening may not run: its notification can't be seen, because the app's notifications are off or the
     * "Quick start" channel is blocked in Android's settings. Null when it can. A channel not made yet isn't blocked:
     * it is made at the first notification, quietly.
     */
    fun blockedReason(context: Context): String? {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return "Radio's notifications are turned off in Android's settings, so wake phrases are off. Turn them on to listen."
        }
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return "The \"Quick start\" notification is blocked in Android's settings, so wake phrases are off. Allow it to listen."
        }
        return null
    }

    fun remove(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
}

/** After a restart or an update, put the quick-start button back (a service can't be started from here). */
class QuickStartReceiver : BroadcastReceiver() {
    companion object {
        /** The wake notification was swiped away (its delete intent): put it back. */
        const val ACTION_DISMISSED = "dev.burooj.cockpitradio.action.QUICK_START_DISMISSED"
    }

    override fun onReceive(context: Context, intent: Intent) {
        // Only what it asked for (the manifest filter is not a guarantee against an explicit intent), and its own delete intent.
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> QuickStart.post(context)
            // Swiped away while wake listening runs: the service puts back what it was showing. With nothing listening
            // (the switch is Off, or the service stopped) the notification is only the lock-screen button: the swipe stands.
            ACTION_DISMISSED -> WakeService.running?.repost()
        }
    }
}
