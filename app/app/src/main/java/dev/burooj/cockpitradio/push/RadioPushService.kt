package dev.burooj.cockpitradio.push

import android.util.Log
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Where the ntfy app (the UnifiedPush distributor) hands Radio what it receives, even when Radio
 * is closed: the system starts this service for each event.
 */
class RadioPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val settings = PushSettings(this)
        val keys = endpoint.pubKeySet
        if (keys == null) {
            // Without Radio's key nothing can be encrypted to it, and replies must never travel in the clear.
            Log.w(TAG, "ntfy made an address for Radio but no encryption keys: not using it")
            settings.saveEndpointWithoutKeys("The push service (ntfy) gave no encryption keys, so replies can't be sent to this phone safely.")
            return
        }
        settings.saveEndpoint(endpoint.url, keys.pubKey, keys.auth)
        Log.i(TAG, "ntfy made an address for Radio on ${endpoint.url.substringAfter("://").substringBefore('/')}")
        PushRegistrationWork.schedule(this)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        PushHandler.handle(this, message.content, message.decrypted)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(TAG, "The push service refused Radio's registration: $reason")
        PushSettings(this).registrationProblem = "The push service (ntfy) refused the registration: $reason"
    }

    override fun onUnregistered(instance: String) {
        Log.i(TAG, "The push service dropped Radio's registration")
        // The backend is told by the worker, which retries until it is: a service that returns here
        // must not leave the removal in an unawaited coroutine.
        PushSettings(this).dropEndpoint()
        PushRegistrationWork.schedule(this)
    }

    private companion object {
        const val TAG = "CockpitRadioPush"
    }
}
