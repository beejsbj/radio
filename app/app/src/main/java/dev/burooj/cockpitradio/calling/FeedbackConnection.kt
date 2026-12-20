package dev.burooj.cockpitradio.calling

import android.net.ConnectivityManager
import android.net.Network

/** Only a request spoken entirely on the current connection can authorize words.
 * Observe for the call's lifetime, including when the activity is asleep. */
internal class FeedbackConnection(private val now: () -> Long) : ConnectivityManager.NetworkCallback() {
    @Volatile private var since = Long.MAX_VALUE
    private var manager: ConnectivityManager? = null

    fun start(connectivity: ConnectivityManager) {
        // Unknown connectivity leaves attachment off. Metadata has its own retry path.
        manager = runCatching { connectivity.apply { registerDefaultNetworkCallback(this@FeedbackConnection) } }.getOrNull()
    }

    override fun onAvailable(network: Network) { since = now() }
    override fun onLost(network: Network) { since = Long.MAX_VALUE }

    fun permits(startedAt: Long) = startedAt > since

    fun stop() {
        runCatching { manager?.unregisterNetworkCallback(this) }
        manager = null
        since = Long.MAX_VALUE
    }
}
