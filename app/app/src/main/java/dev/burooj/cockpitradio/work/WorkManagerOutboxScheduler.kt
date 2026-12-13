package dev.burooj.cockpitradio.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dev.burooj.cockpitradio.store.OutboxScheduler
import java.util.concurrent.TimeUnit

/**
 * Asks WorkManager for one delivery pass, to run once the phone has a network.
 *
 * Requests queue behind one another (APPEND_OR_REPLACE) instead of replacing a pass that is
 * running: a message queued just after the running pass read the queue still gets its own pass.
 * Extra passes are cheap, because the outbox's lease lets only one drain at a time and a pass that
 * finds the queue empty ends at once.
 */
class WorkManagerOutboxScheduler(private val context: Context) : OutboxScheduler {
    override fun schedule() {
        val request = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            // A retry means the backend couldn't be reached. Linear, so that a long tailnet outage
            // doesn't push the next try hours away the way doubling would (Android caps it at 5 hours).
            .setBackoffCriteria(BackoffPolicy.LINEAR, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    companion object {
        const val UNIQUE_NAME = "outbox-drain"
        private const val BACKOFF_SECONDS = 20L
    }
}
