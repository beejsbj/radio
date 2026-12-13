package dev.burooj.cockpitradio.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.store.Drain

/**
 * Delivers the outbox when Radio isn't open (T-228). WorkManager starts it once the phone has a
 * network, but a network is not the same as the backend: the plugin is on the tailnet, and a phone
 * on Wi-Fi with the tailnet down has one without the other. So "couldn't reach it" is not a
 * failure: the messages stay queued and the worker asks WorkManager to try again after a longer
 * wait each time. It never gives up on a message; only the backend refusing one for good
 * (an unknown bot) marks it not sent, which the outbox does itself.
 */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val outbox = RadioGraph.get(applicationContext).outbox
        return when (val drained = outbox.drainAll()) {
            Drain.Done -> {
                Log.i(TAG, "Delivered the queue (attempt ${runAttemptCount + 1})")
                Result.success()
            }
            is Drain.WillRetry -> {
                Log.i(TAG, "Can't reach the backend yet, will try again: ${drained.reason}")
                Result.retry()
            }
        }
    }

    private companion object {
        const val TAG = "CockpitRadioOutbox"
    }
}
