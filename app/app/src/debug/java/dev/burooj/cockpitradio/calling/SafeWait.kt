package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.delay

/**
 * Wait [ms], asking [unsafe] before the wait and every [pollMs] during it (T-237, Hydrogen's review of
 * PR #8: the probe's pauses between replies went unwatched). Returns why it stopped waiting, or null
 * once the whole wait has passed with nothing wrong.
 */
internal suspend fun waitWhileSafe(ms: Long, pollMs: Long, unsafe: () -> String?, pause: suspend (Long) -> Unit = { delay(it) }): String? {
    var left = ms
    while (true) {
        unsafe()?.let { return it }
        if (left <= 0) return null
        val step = minOf(left, pollMs)
        pause(step)
        left -= step
    }
}
