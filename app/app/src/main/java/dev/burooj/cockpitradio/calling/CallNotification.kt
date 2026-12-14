package dev.burooj.cockpitradio.calling

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R

/**
 * The notification a call shows while it is open (T-273): Android's ongoing-call notification, as a
 * phone or VoIP call has. Call style, with the bot as the other end of the call (its name and face),
 * Hang up, a timer from when the call began, and a request to be promoted, which is what puts the
 * call's chip in the status bar. A tap goes back to the call screen.
 *
 * Silent: the channel makes no sound and no vibration. The call itself is the only thing that speaks.
 * Not colorized, which promotion forbids.
 */
internal object CallNotification {
    const val CHANNEL = "calls"

    /** [face] is the bot's round picture, or its initial ([dev.burooj.cockpitradio.push.BotFaces]); [held]: a phone call has the audio. */
    fun build(context: Context, botName: String, face: Bitmap?, held: Boolean = false, startedAt: Long = System.currentTimeMillis()): Notification {
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val hangUp = PendingIntent.getService(
            context, 1, Intent(context, CallService::class.java).setAction(CallService.ACTION_END), PendingIntent.FLAG_IMMUTABLE,
        )
        val bot = Person.Builder()
            .setName(botName)
            .setKey("bot:$botName")
            .apply { if (face != null) setIcon(IconCompat.createWithBitmap(face)) }
            .build()
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(bot, hangUp))
            .setContentTitle(botName)
            // Otherwise the call style's own "Ongoing call".
            .apply { if (held) setContentText("On hold: phone call") }
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(open)
            .setWhen(startedAt)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setRequestPromotedOngoing(true)
            .setColorized(false)
            .build()
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Calls", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
                description = "Shown while a call is open."
            },
        )
    }
}
