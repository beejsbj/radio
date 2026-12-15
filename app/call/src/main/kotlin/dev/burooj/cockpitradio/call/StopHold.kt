package dev.burooj.cockpitradio.call

/**
 * Quiet after a stop (T-217, T-355). Once Burooj has stopped what was playing, what waits to be said (a card, a reply
 * queued behind the one he stopped) waits [HOLD_MS] from the stop, and from the end of each turn of his that began
 * before the hold ran out: room for what he stopped it to say. Never past [CAP_MS] from the stop, so a talkative call
 * still hears it; after the hold it waits for the call's next quiet moment as before.
 */
internal class StopHold {
    private var cap = Long.MIN_VALUE

    /** When the last stop was. */
    var stoppedAt = Long.MIN_VALUE
        private set

    /** Nothing waiting is said before this. */
    var until = Long.MIN_VALUE
        private set

    fun stopped(at: Long) {
        stoppedAt = at
        cap = at + CAP_MS
        until = minOf(at + HOLD_MS, cap)
    }

    /** A turn of his, begun at [startedAt] and ended at [at]: one begun inside the hold renews it, even if it ends after. */
    fun turn(startedAt: Long, at: Long) {
        if (startedAt < until) until = minOf(maxOf(until, at + HOLD_MS), cap)
    }

    fun holds(at: Long): Boolean = at < until

    companion object {
        const val HOLD_MS = 10_000L
        const val CAP_MS = 60_000L
    }
}
