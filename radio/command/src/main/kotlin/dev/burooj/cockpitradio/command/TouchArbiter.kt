package dev.burooj.cockpitradio.command

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Ported from Freefall for Android (`dev.zenithblue.freefall.arbiter.TouchArbiter`).
 *
 * Difference from Freefall: in Radio Command mode, the user's touch ENDS the active job
 * immediately rather than pausing it.
 *
 * Fixes:
 * - Tokenized `beginJob(): Long` / `endJob(token: Long)` so a cancelled job's `finally` never
 *   clears a newer job's touch protection (A6).
 * - `shouldIgnoreTouch` ignores touches while a question is open or on Radio's own window (A4).
 * - `addJobStateListener` lets Android's `FLAG_WATCH_OUTSIDE_TOUCH` overlay show only during a job (A5).
 */
class TouchArbiter(
    private val nowNs: () -> Long = { System.nanoTime() },
    @Volatile var shouldIgnoreTouch: () -> Boolean = { false },
) {
    fun interface Listener {
        fun onUserInterrupted(cause: String)
    }

    fun interface JobStateListener {
        fun onJobActiveChanged(active: Boolean)
    }

    private val tokenSeq = AtomicLong(0L)

    @Volatile
    private var activeToken: Long = 0L

    @Volatile
    var jobActive: Boolean = false
        private set

    @Volatile
    var lastStopCause: String = ""
        private set

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val jobStateListeners = CopyOnWriteArrayList<JobStateListener>()

    private var touchMaskFromNs = 0L
    private var touchMaskUntilNs = 0L

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun addJobStateListener(listener: JobStateListener) {
        jobStateListeners.add(listener)
    }

    fun removeJobStateListener(listener: JobStateListener) {
        jobStateListeners.remove(listener)
    }

    fun beginJob(): Long {
        val token = tokenSeq.incrementAndGet()
        synchronized(this) {
            activeToken = token
            jobActive = true
            lastStopCause = ""
        }
        notifyJobState(true)
        return token
    }

    /** Only clears job state when [token] is still the current job. */
    fun endJob(token: Long) {
        val cleared =
            synchronized(this) {
                if (token == 0L || token != activeToken) return
                activeToken = 0L
                jobActive = false
                touchMaskFromNs = 0L
                touchMaskUntilNs = 0L
                true
            }
        if (cleared) notifyJobState(false)
    }

    /** A Radio gesture starts now. */
    @Synchronized
    fun actionStarted(
        gesture: Boolean,
        tNs: Long = nowNs(),
    ) {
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
        if (gesture) {
            touchMaskUntilNs = tNs + TOUCH_GRACE_MS * NS_PER_MS
        }
    }

    @Synchronized
    fun actionSettled(tNs: Long = nowNs()) {
        // Kept for call-site compatibility with CommandLoop.
    }

    /** True when a touch at [tNs] belongs to Radio's own gesture. */
    fun isOwnTouch(tNs: Long): Boolean = synchronized(this) { tNs in touchMaskFromNs..touchMaskUntilNs }

    /** Called on a real touch (`MotionEvent.ACTION_OUTSIDE`) outside Radio's own gestures. */
    fun onUserTouch(
        tNs: Long = nowNs(),
        cause: String = "touch",
    ): Boolean {
        if (shouldIgnoreTouch()) return false
        val shouldStop =
            synchronized(this) {
                if (!jobActive) return false
                if (tNs in touchMaskFromNs..touchMaskUntilNs) return false
                activeToken = 0L
                jobActive = false
                lastStopCause = cause
                true
            }
        if (shouldStop) {
            notifyJobState(false)
            for (listener in listeners) listener.onUserInterrupted(cause)
        }
        return shouldStop
    }

    private fun notifyJobState(active: Boolean) {
        for (listener in jobStateListeners) listener.onJobActiveChanged(active)
    }

    companion object {
        const val TOUCH_GRACE_MS = 350L
        const val HOLD_MS = 1_000L
        const val LAUNCH_HOLD_MS = 3_000L
        const val NS_PER_MS = 1_000_000L
        const val MAX_EVENT_WAIT_MS = 5_000L

        /** Converts a delayed MotionEvent timestamp onto [arrivalNs]'s base. */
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
