package dev.burooj.cockpitradio.command

import java.util.concurrent.CopyOnWriteArrayList

/** Accessibility event kinds relevant to distinguishing user touches from Radio's own actions. */
enum class ArbiterUiEvent {
    CLICKED,
    LONG_CLICKED,
    SCROLLED,
    TOUCH_START,
    OTHER,
}

/**
 * Ported from Freefall for Android (`dev.zenithblue.freefall.arbiter.TouchArbiter`).
 *
 * Difference from Freefall: in Radio Command mode, the user's touch ENDS the active job
 * immediately rather than pausing it.
 */
class TouchArbiter(
    private val nowNs: () -> Long = { System.nanoTime() },
) {
    fun interface Listener {
        fun onUserInterrupted(cause: String)
    }

    @Volatile
    var jobActive: Boolean = false
        private set

    @Volatile
    var lastStopCause: String = ""
        private set

    private val listeners = CopyOnWriteArrayList<Listener>()

    private var eventMaskFromNs = 0L
    private var eventMaskUntilNs = 0L
    private var eventMaskHoldNs = 0L
    private var touchMaskFromNs = 0L
    private var touchMaskUntilNs = 0L

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    @Synchronized
    fun beginJob() {
        jobActive = true
        lastStopCause = ""
    }

    @Synchronized
    fun endJob() {
        jobActive = false
        touchMaskFromNs = 0L
        touchMaskUntilNs = 0L
        eventMaskFromNs = 0L
        eventMaskUntilNs = 0L
        eventMaskHoldNs = 0L
    }

    /** A Radio device action starts now. [gesture] is true when dispatching a touch gesture. */
    @Synchronized
    fun actionStarted(
        gesture: Boolean,
        tNs: Long = nowNs(),
    ) {
        eventMaskFromNs = tNs
        eventMaskUntilNs = Long.MAX_VALUE
        if (gesture) {
            touchMaskFromNs = tNs
            touchMaskUntilNs = Long.MAX_VALUE
        }
    }

    @Synchronized
    fun actionEnded(
        gesture: Boolean,
        holdMs: Long = HOLD_MS,
        tNs: Long = nowNs(),
    ) {
        eventMaskUntilNs = tNs + SETTLE_CAP_MS * NS_PER_MS
        eventMaskHoldNs = tNs + holdMs.coerceIn(0L, SETTLE_CAP_MS) * NS_PER_MS
        if (gesture) {
            touchMaskUntilNs = tNs + TOUCH_GRACE_MS * NS_PER_MS
        }
    }

    @Synchronized
    fun actionSettled(tNs: Long = nowNs()) {
        val until = maxOf(tNs + EVENT_GRACE_MS * NS_PER_MS, eventMaskHoldNs)
        if (until < eventMaskUntilNs) eventMaskUntilNs = until
    }

    /** True when a touch at [tNs] belongs to Radio's own action. */
    fun isOwnTouch(tNs: Long): Boolean = synchronized(this) { tNs in touchMaskFromNs..touchMaskUntilNs }

    /** Called on a real touch or hardware interaction outside Radio's own windows. */
    fun onUserTouch(
        tNs: Long = nowNs(),
        cause: String = "touch",
    ): Boolean {
        val shouldStop =
            synchronized(this) {
                if (!jobActive) return false
                if (tNs in touchMaskFromNs..touchMaskUntilNs) return false
                jobActive = false
                lastStopCause = cause
                true
            }
        if (shouldStop) {
            for (listener in listeners) listener.onUserInterrupted(cause)
        }
        return shouldStop
    }

    /** Called for accessibility events (clicks/scrolls outside Radio's masked action window). */
    fun onUiEvent(
        kind: ArbiterUiEvent,
        tNs: Long = nowNs(),
    ): Boolean {
        if (kind == ArbiterUiEvent.TOUCH_START) {
            return onUserTouch(tNs, cause = "touch")
        }
        if (kind != ArbiterUiEvent.CLICKED && kind != ArbiterUiEvent.LONG_CLICKED && kind != ArbiterUiEvent.SCROLLED) {
            return false
        }
        val shouldStop =
            synchronized(this) {
                if (!jobActive) return false
                if (tNs in eventMaskFromNs..eventMaskUntilNs) return false
                jobActive = false
                lastStopCause = "event_${kind.name.lowercase()}"
                true
            }
        if (shouldStop) {
            for (listener in listeners) listener.onUserInterrupted(lastStopCause)
        }
        return shouldStop
    }

    companion object {
        const val TOUCH_GRACE_MS = 350L
        const val EVENT_GRACE_MS = 350L
        const val SETTLE_CAP_MS = 3_000L
        const val HOLD_MS = 1_000L
        const val LAUNCH_HOLD_MS = 3_000L
        const val NS_PER_MS = 1_000_000L
        const val MAX_EVENT_WAIT_MS = 5_000L

        /** Converts a delayed MotionEvent/AccessibilityEvent timestamp onto [arrivalNs]'s base. */
        fun eventTimeNs(
            arrivalNs: Long,
            uptimeNowMs: Long,
            eventTimeMs: Long,
        ): Long {
            val waitedMs = uptimeNowMs - eventTimeMs
            return if (eventTimeMs > 0L && waitedMs in 0L..MAX_EVENT_WAIT_MS) {
                arrivalNs - waitedMs * NS_PER_MS
            } else {
                arrivalNs
            }
        }
    }
}
