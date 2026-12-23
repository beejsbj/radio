package dev.burooj.radiospokentest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * DUMP-gated receiver used by `tools/spoken-tests.py` to post/clear invented notifications
 * and reset/read [TestState]. Never handles real user messages.
 */
class TestControlReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            ACTION_POST_NOTIFICATION -> postNotification(context, intent)
            ACTION_CLEAR_NOTIFICATIONS -> clearNotifications(context)
            ACTION_RESET_STATE -> TestState.reset(context)
            ACTION_GET_STATE -> TestState.write(context, TestState.read(context))
        }
    }

    private fun postNotification(
        context: Context,
        intent: Intent,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "Spoken test messages", NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannel(channel)

        val id = intent.getIntExtra("id", 101)
        val tag = intent.getStringExtra("tag") ?: "spoken_test"
        val title = intent.getStringExtra("title") ?: "Alex Vance"
        val text = intent.getStringExtra("text") ?: "Meet by the blue fountain at four."
        val withReply = intent.getBooleanExtra("with_reply", false)

        val builder =
            Notification
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(false)

        if (withReply) {
            val remoteInput =
                RemoteInput
                    .Builder(ReplyReceiver.EXTRA_REPLY_TEXT)
                    .setLabel("Reply")
                    .build()
            val replyIntent =
                Intent(context, ReplyReceiver::class.java).apply {
                    putExtra(ReplyReceiver.EXTRA_SENDER, title)
                }
            val pendingIntent =
                PendingIntent.getBroadcast(
                    context,
                    id,
                    replyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
            val action =
                Notification.Action
                    .Builder(android.R.drawable.ic_menu_send, "Reply", pendingIntent)
                    .addRemoteInput(remoteInput)
                    .build()
            builder.addAction(action)
        }

        manager.notify(tag, id, builder.build())
    }

    private fun clearNotifications(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancelAll()
    }

    companion object {
        const val CHANNEL_ID = "spoken_test_channel"
        const val ACTION_POST_NOTIFICATION = "dev.burooj.radiospokentest.POST_NOTIFICATION"
        const val ACTION_CLEAR_NOTIFICATIONS = "dev.burooj.radiospokentest.CLEAR_NOTIFICATIONS"
        const val ACTION_RESET_STATE = "dev.burooj.radiospokentest.RESET_STATE"
        const val ACTION_GET_STATE = "dev.burooj.radiospokentest.GET_STATE"
    }
}

/** Captures simulated RemoteInput notification replies locally in [TestState]. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val replyText = results.getCharSequence(EXTRA_REPLY_TEXT)?.toString() ?: return
        val sender = intent.getStringExtra(EXTRA_SENDER).orEmpty()
        TestState.recordReply(context, sender, replyText)
    }

    companion object {
        const val EXTRA_REPLY_TEXT = "spoken_reply_text"
        const val EXTRA_SENDER = "spoken_sender"
    }
}
