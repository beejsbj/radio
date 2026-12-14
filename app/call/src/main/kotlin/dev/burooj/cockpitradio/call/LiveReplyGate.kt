package dev.burooj.cockpitradio.call

import java.time.Instant

/**
 * Which voice replies may play by themselves while a conversation is on screen (T-224).
 *
 * Only a reply that arrived live qualifies: one the bot made after the screen came on ([openedAtMs]), and that
 * nothing has played yet ([alreadyHeard]: a push that spoke it, or an earlier visit). Everything the phone
 * learns about after the fact (catch-up, history, scrolling back, a stream replay after a reconnect) was made
 * earlier, so it is older than the screen and never plays itself; it has a play button instead.
 *
 * The reply's time is the plugin's clock and [openedAtMs] the phone's, so a few seconds of difference
 * ([SKEW_MS]) are forgiven. A reply with no readable time is not played: the button is the safe side.
 */
class LiveReplyGate(private val openedAtMs: Long) {
    private val admitted = mutableSetOf<String>()

    /** True once for a reply [id] made at [at] (an ISO-8601 instant) that may play now. */
    fun admit(id: String, at: String?, alreadyHeard: Boolean): Boolean {
        if (alreadyHeard || id in admitted) return false
        val madeAt = at?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return false
        if (madeAt < openedAtMs - SKEW_MS) return false
        return admitted.add(id)
    }

    companion object {
        const val SKEW_MS = 5_000L
    }
}
