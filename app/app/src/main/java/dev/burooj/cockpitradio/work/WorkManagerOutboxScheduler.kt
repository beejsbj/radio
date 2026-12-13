package dev.burooj.cockpitradio.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import dev.burooj.cockpitradio.store.OutboxScheduler
import java.util.concurrent.TimeUnit

/**
 * Asks WorkManager for one delivery pass, to run once the phone has a network.
 *
 * Expedited, because a reply typed in a notification, or a message sent just before backing out, is
 * wanted now: ordinary work waits for a maintenance window in Doze, which can be minutes (T-238 F1).
 * If the system has no expedited quota left the request runs as ordinary work instead.
 *
 * Each request REPLACES the one before it (T-238 F2). The alternative, queuing behind it, makes a
 * new message wait out the earlier pass's backoff, which after a long outage is many minutes even
 * though the route is back. Replacing is safe because the outbox's lease is let go when a pass is
 * cancelled and the message it was sending, still queued, is sent again under the same id (the
 * backend de-dupes by it). So every send starts a fresh pass with no backoff, and a message queued
 * just after a pass read the queue is picked up by the new pass.
 */
class WorkManagerOutboxScheduler(private val context: Context) : OutboxScheduler {
    override fun schedule() {
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request())
    }

    /** The request [schedule] enqueues, exposed so a test can read how it is asked to run. */
    fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<OutboxWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        // A retry means the backend couldn't be reached. Linear, so that a long tailnet outage
        // doesn't push the next try hours away the way doubling would (Android caps it at 5 hours).
        .setBackoffCriteria(BackoffPolicy.LINEAR, BACKOFF_SECONDS, TimeUnit.SECONDS)
        .build()

    companion object {
        const val UNIQUE_NAME = "outbox-drain"
        private const val BACKOFF_SECONDS = 20L
    }
}
