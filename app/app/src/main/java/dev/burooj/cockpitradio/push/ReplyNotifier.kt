package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.voice.ReplyPlaybackService

/**
 * Radio's own notifications for a bot's replies: the bot's face, its words, and a Reply box.
 *
 * A bot has one notification, which grows as it says more and shows Burooj's replies from the
 * box, like a messaging app. A reply typed in the box goes through the outbox, so the background
 * worker sends it (T-228) even though Radio is closed.
 *
 * Two channels: replies that sound as Android's default does, and a silent one (nothing rings or
 * vibrates) that [PushSettings.quiet] switches to.
 */
class ReplyNotifier(context: Context, private val settings: PushSettings = PushSettings(context)) {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)

    fun ensureChannels() {
        val system = context.getSystemService(NotificationManager::class.java)
        system.createNotificationChannel(
            NotificationChannel(CHANNEL_REPLIES, "Replies", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A bot's reply when Radio is closed"
            },
        )
        system.createNotificationChannel(
            NotificationChannel(CHANNEL_QUIET, "Replies (silent)", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Replies with no sound or vibration"
                enableVibration(false)
                setSound(null, null)
            },
        )
    }

    /**
     * Shows [payload] as [bot]'s reply (or [PushPayload.botId]'s when the bot list has none), with [face].
     * With [playOnTap] (a voice reply nobody is hearing yet, T-224) tapping the notification speaks the reply
     * instead of opening Radio, and an Open action takes its place.
     */
    fun showReply(payload: PushPayload, bot: Bot?, face: android.graphics.Bitmap, playOnTap: Boolean = false) = synchronized(LOCK) {
        val name = bot?.name ?: payload.botId
        val style = styleFor(payload.botId, name, face)
        val message = NotificationCompat.MessagingStyle.Message(payload.text, System.currentTimeMillis(), person(name, face, payload.botId))
        message.extras.putString(EXTRA_MESSAGE_ID, payload.messageId)
        style.addMessage(message)
        post(payload.botId, name, face, style, alertAgain = true, play = if (playOnTap) payload.messageId to payload.text else null)
    }

    /** What a tap on a voice reply's notification speaks: the reply's id and words. */
    private fun playIntent(botId: String, name: String, play: Pair<String, String>): PendingIntent = PendingIntent.getForegroundService(
        context, notificationId(botId),
        ReplyPlaybackService.playIntent(context, botId, name, play.first, play.second),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** After Burooj answered from the box: show his words in the notification and stop the spinner. */
    fun showSentReply(botId: String, name: String, face: android.graphics.Bitmap, text: String) = synchronized(LOCK) {
        val style = styleFor(botId, name, face)
        style.addMessage(text, System.currentTimeMillis(), null as Person?)
        post(botId, name, face, style, alertAgain = false)
    }

    /**
     * What a push left out arrived after the notification was shown: redraw it with the bot's [face]
     * on every message it said, and (when given) [fullText] in place of the cut-short message
     * [messageId], without alerting again. Does nothing when the notification is gone.
     */
    fun refresh(botId: String, name: String, face: android.graphics.Bitmap, messageId: String? = null, fullText: String? = null) = synchronized(LOCK) {
        val existing = existingStyle(botId) ?: return@synchronized
        // A voice reply's notification speaks it when tapped: that stays, with the whole reply once it is known.
        val extras = existingNotification(botId)?.extras
        val playId = extras?.getString(EXTRA_PLAY_ID)
        val play = playId?.let { id ->
            id to (if (fullText != null && id == messageId) fullText else extras.getString(EXTRA_PLAY_TEXT).orEmpty())
        }
        val me = Person.Builder().setName("You").build()
        val style = NotificationCompat.MessagingStyle(me).setConversationTitle(name)
        val bot = person(name, face, botId)
        for (m in existing.messages) {
            if (m.person == null) {
                style.addMessage(m)
                continue
            }
            // A new Person, not the old one: it carries the face, and the old one carries the letter.
            val text = if (fullText != null && m.extras.getString(EXTRA_MESSAGE_ID) == messageId) fullText else m.text
            val redrawn = NotificationCompat.MessagingStyle.Message(text, m.timestamp, bot)
            redrawn.extras.putAll(m.extras)
            style.addMessage(redrawn)
        }
        post(botId, name, face, style, alertAgain = false, play = play)
    }

    fun cancel(botId: String) = manager.cancel(botId, notificationId(botId))

    private fun person(name: String, face: android.graphics.Bitmap, botId: String) =
        Person.Builder().setName(name).setKey(botId).setIcon(IconCompat.createWithBitmap(face)).build()

    private fun existingNotification(botId: String): android.app.Notification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == notificationId(botId) && it.tag == botId }
            ?.notification

    private fun existingStyle(botId: String): NotificationCompat.MessagingStyle? =
        existingNotification(botId)?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }

    private fun styleFor(botId: String, name: String, face: android.graphics.Bitmap): NotificationCompat.MessagingStyle {
        val me = Person.Builder().setName("You").build()
        val existing = existingStyle(botId)
        val style = NotificationCompat.MessagingStyle(me).setConversationTitle(name)
        // Keep what was said before, so a second reply adds to the notification instead of replacing it.
        existing?.messages?.takeLast(MAX_KEPT)?.forEach { style.addMessage(it) }
        return style
    }

    private fun post(
        botId: String, name: String, face: android.graphics.Bitmap, style: NotificationCompat.MessagingStyle, alertAgain: Boolean,
        play: Pair<String, String>? = null,
    ) {
        ensureChannels()
        val id = notificationId(botId)
        val open = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_BOT, botId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val replyBox = RemoteInput.Builder(KEY_REPLY).setLabel("Reply to $name").build()
        val send = PendingIntent.getBroadcast(
            context, id,
            Intent(context, ReplyReceiver::class.java).putExtra(MainActivity.EXTRA_BOT, botId).setPackage(context.packageName),
            // A reply box fills the intent in later, so it must stay mutable.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_send, "Reply", send)
            .addRemoteInput(replyBox)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        val notification = NotificationCompat.Builder(context, if (settings.quiet) CHANNEL_QUIET else CHANNEL_REPLIES)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(face)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(play?.let { playIntent(botId, name, it) } ?: open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!alertAgain)
            .addAction(replyAction)
            .apply {
                if (play != null) {
                    addAction(R.drawable.ic_notification, "Open", open)
                    // Kept on the notification so a redraw (refresh) can put the tap-to-play back.
                    addExtras(android.os.Bundle().apply { putString(EXTRA_PLAY_ID, play.first); putString(EXTRA_PLAY_TEXT, play.second) })
                }
            }
            .build()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            manager.notify(botId, id, notification)
        }
    }

    companion object {
        const val CHANNEL_REPLIES = "replies"
        const val CHANNEL_QUIET = "replies_quiet"
        const val KEY_REPLY = "reply_text"
        private const val EXTRA_MESSAGE_ID = "message_id"
        private const val EXTRA_PLAY_ID = "play_message_id"
        private const val EXTRA_PLAY_TEXT = "play_text"

        /**
         * Every change to a notification reads what is showing, rebuilds it and posts it back, from
         * whichever thread the push service, the follow-up job or the reply box runs on. One at a
         * time, or a second reply that lands mid-way is overwritten by the first one's post.
         */
        private val LOCK = Any()
        private const val MAX_KEPT = 6

        /** One stable id per bot, so its notification is replaced rather than stacked. */
        @VisibleForTesting
        fun notificationId(botId: String): Int = botId.hashCode() and 0x7fffffff
    }
}
