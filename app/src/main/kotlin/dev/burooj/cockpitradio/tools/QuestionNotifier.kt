package dev.burooj.cockpitradio.tools

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.danielealbano.androidremotecontrolmcp.R
import com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.Question
import dev.burooj.cockpitradio.contract.Questions
import javax.inject.Inject

private const val CHANNEL = "radio_questions"
private const val TAG = "radio_question"
private const val MOST_ACTIONS = 3
private const val QUESTION = "question"
private const val OPTION = "option"

/** Shows the current question as a notification, with a button for each answer. */
class QuestionNotifier
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val questions: Questions,
    ) {
        suspend fun run() {
            val manager = context.getSystemService(NotificationManager::class.java)
            val name = context.getString(R.string.radio_questions)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_HIGH))
            questions.current.collect { question ->
                // Each question alerts anew. The first null also clears one left by a process that died
                manager.cancel(TAG, 0)
                if (question != null) manager.notify(TAG, 0, build(question))
            }
        }

        private fun build(question: Question) =
            NotificationCompat
                .Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.radio_asks))
                .setContentText(question.text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(question.text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .apply { question.options.take(MOST_ACTIONS).forEach { addAction(action(question, it)) } }
                .build()

        private fun action(
            question: Question,
            option: Option,
        ): NotificationCompat.Action {
            val intent =
                Intent(context, QuestionAnswerReceiver::class.java)
                    // Makes each button's intent its own
                    .setData(Uri.fromParts("radio", question.id, option.id))
                    .putExtra(QUESTION, question.id)
                    .putExtra(OPTION, option.id)
            val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Action
                .Builder(0, option.label, pending)
                .setAuthenticationRequired(true)
                .build()
        }
    }

@AndroidEntryPoint
class QuestionAnswerReceiver : BroadcastReceiver() {
    @Inject
    lateinit var questions: Questions

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val question = intent.getStringExtra(QUESTION) ?: return
        val option = intent.getStringExtra(OPTION) ?: return
        // The shade would cover the button he just allowed Radio to tap
        McpAccessibilityService.instance?.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE,
        )
        questions.answer(question, Answer.Picked(option))
    }
}
