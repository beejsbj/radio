package dev.burooj.cockpitradio.push

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.burooj.cockpitradio.RadioGraph
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * What a push could not carry, fetched from the backend once there is a network, even with Radio
 * closed: a bot's picture (so the notification shows its face, not a coloured letter) and the rest
 * of a reply too long for a push. The notification is then redrawn in place, without alerting again.
 *
 * With no bot named it only warms the picture cache for every bot, so the next push already has faces.
 */
class PushFollowUpWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = RadioGraph.get(applicationContext)
        val botId = inputData.getString(BOT)
        val messageId = inputData.getString(MESSAGE)
        val faces = BotFaces(applicationContext)
        return try {
            val bots = graph.store.bots()
            if (botId == null) {
                bots.filter { it.faceUrl != null && !faces.hasPicture(it.id) }.forEach { faces.fetch(it, graph.backend) }
                return Result.success()
            }
            val bot = bots.firstOrNull { it.id == botId }
            val name = bot?.name ?: botId
            val notifier = ReplyNotifier(applicationContext)
            // The face first, and drawn at once: the rest of a long reply may take several tries,
            // and the notification should not wait for it to show who is speaking.
            if (bot != null && bot.faceUrl != null && !faces.hasPicture(bot.id) && faces.fetch(bot, graph.backend)) {
                notifier.refresh(botId, name, faces.face(botId, bot))
            }
            if (messageId != null) {
                val fullText = graph.backend.history(botId, null, HISTORY_WINDOW).messages
                    .firstOrNull { it.messageId == messageId && !it.fromBurooj && it.complete }?.text
                if (fullText != null) {
                    notifier.refresh(botId, name, faces.face(botId, bot), messageId, fullText)
                } else {
                    // The reply isn't in the newest page, or isn't finished: it can be asked for again.
                    if (runAttemptCount < MAX_ATTEMPTS) return Result.retry()
                    Log.w(TAG, "Gave up fetching the rest of a long reply from $botId")
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Couldn't fetch what a push left out yet (attempt $runAttemptCount): ${e.message}")
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val BOT = "bot"
        const val MESSAGE = "message_id"
        private const val TAG = "CockpitRadioPush"
        private const val HISTORY_WINDOW = 20
        private const val MAX_ATTEMPTS = 8
    }
}

object PushFollowUpWork {
    /** Fetches [botId]'s picture and/or the full text of [messageId] (a truncated reply), then redraws its notification. */
    fun schedule(context: Context, botId: String, messageId: String?, face: Boolean) {
        val request = OneTimeWorkRequestBuilder<PushFollowUpWorker>()
            .setInputData(Data.Builder().putString(PushFollowUpWorker.BOT, botId).apply {
                if (messageId != null) putString(PushFollowUpWorker.MESSAGE, messageId)
            }.build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 20, TimeUnit.SECONDS)
            .build()
        // One job per bot and message: a second push for the same bot does not cancel the first's fetch.
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("push-follow-up-$botId-${messageId ?: "face"}", ExistingWorkPolicy.KEEP, request)
    }

    /** Keeps every bot's picture in the cache, so a push that arrives with Radio closed already has faces. */
    fun prefetchFaces(context: Context) {
        val request = OneTimeWorkRequestBuilder<PushFollowUpWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 20, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("push-faces-prefetch", ExistingWorkPolicy.KEEP, request)
    }
}
