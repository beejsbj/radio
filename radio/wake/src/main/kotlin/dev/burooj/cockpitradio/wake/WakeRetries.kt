package dev.burooj.cockpitradio.wake

/** When to try the microphone again after it failed, and when to ask him for help. Never gives up. */
internal class WakeRetries {
    data class Next(
        val waitMs: Long,
        /** Android may give a service it started itself only silence. A tap gives the microphone back. */
        val askForTap: Boolean,
    )

    private var failures = 0

    /** The last try failed, and nothing has been heard since. */
    val failing: Boolean get() = failures > 0

    fun failed(): Next {
        val next = Next(WAITS_MS[minOf(failures, WAITS_MS.lastIndex)], askForTap = failures == WAITS_MS.lastIndex)
        failures++
        return next
    }

    /** The microphone works, or he has just tapped. */
    fun hearing() {
        failures = 0
    }

    private companion object {
        val WAITS_MS = longArrayOf(2_000, 10_000, 30_000, 120_000)
    }
}
