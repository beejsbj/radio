package dev.burooj.cockpitradio.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * The downloads in flight, one at a time for each [K]: asking for a key that is already downloading
 * joins that download instead of starting another.
 */
class Downloads<K, V>(private val scope: CoroutineScope) {
    private val running = mutableMapOf<K, Deferred<V>>()

    @Synchronized
    fun isActive(key: K): Boolean = running[key]?.isActive == true

    @Synchronized
    fun start(key: K, block: suspend () -> V): Deferred<V> =
        running[key]?.takeIf { it.isActive } ?: scope.async { block() }.also { running[key] = it }
}
