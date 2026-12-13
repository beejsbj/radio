package dev.burooj.cockpitradio.push

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.BackendException
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Keeps the backend's idea of this phone's push address right: tells it the address and keys the
 * ntfy app made for Radio (so the plugin can encrypt and publish this phone's replies), and tells
 * it when the ntfy app dropped Radio. Network being up is not the tailnet being reachable, so an
 * unreachable backend retries later; a refusal (the plugin rejected the address) is recorded for
 * the setup screen and not retried, since asking again would be refused again.
 */
class PushRegistrationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val settings = PushSettings(applicationContext)
        val backend = RadioGraph.get(applicationContext).backend
        val endpoint = settings.endpoint
        val p256dh = settings.p256dh
        val auth = settings.auth
        return try {
            if (endpoint == null || p256dh == null || auth == null) {
                // Nothing to register. If the ntfy app dropped Radio, the backend still has the old address.
                if (settings.unregisterOwed) {
                    backend.unregisterPush()
                    // A new address may have arrived meanwhile; its registration clears the debt itself.
                    if (settings.endpoint == null) settings.removalDone()
                    Log.i(TAG, "The backend dropped Radio's push address")
                }
                return Result.success()
            }
            if (settings.registered) return Result.success()
            backend.registerPush(endpoint, p256dh, auth)
            // Only the address that was sent counts as registered: a newer one may have arrived meanwhile.
            if (settings.markRegistered(endpoint, p256dh, auth)) Log.i(TAG, "The backend knows Radio's push address")
            else Log.i(TAG, "A newer push address arrived while registering; registering that next")
            if (settings.registrationOwed) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            // WorkManager cancelled this run (a newer registration replaced it): not a backend problem.
            throw e
        } catch (e: BackendException) {
            if (e.retryable) {
                Log.i(TAG, "Couldn't update the backend's push address yet (attempt $runAttemptCount): ${e.message}")
                Result.retry()
            } else {
                settings.registrationProblem = e.message ?: "The backend refused Radio's push address"
                Log.w(TAG, "The backend refused the push address: ${e.message}")
                Result.failure()
            }
        } catch (e: Exception) {
            Log.i(TAG, "Couldn't reach the backend about the push address (attempt $runAttemptCount): ${e.message}")
            Result.retry()
        }
    }

    private companion object {
        const val TAG = "CockpitRadioPush"
    }
}

object PushRegistrationWork {
    const val UNIQUE_NAME = "push-registration"

    fun schedule(context: Context) {
        val request = OneTimeWorkRequestBuilder<PushRegistrationWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 20, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}
