package dev.burooj.cockpitradio.command

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/**
 * Tiny bridge letting `McpAccessibilityService` and `ActionExecutorImpl` notify Command mode's
 * [TouchArbiter] without pulling Command dependencies into upstream classes.
 */
object CommandTouchHook {
    @Volatile
    var arbiter: TouchArbiter? = null

    fun actionStarted(gesture: Boolean) {
        arbiter?.actionStarted(gesture, SystemClock.elapsedRealtimeNanos())
    }

    fun actionEnded(gesture: Boolean) {
        arbiter?.actionEnded(gesture, tNs = SystemClock.elapsedRealtimeNanos())
    }

    fun onAccessibilityEvent(event: AccessibilityEvent) {
        val target = arbiter ?: return
        val kind =
            when (event.eventType) {
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> ArbiterUiEvent.TOUCH_START
                AccessibilityEvent.TYPE_VIEW_CLICKED -> ArbiterUiEvent.CLICKED
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> ArbiterUiEvent.LONG_CLICKED
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> ArbiterUiEvent.SCROLLED
                else -> return
            }
        val ts =
            TouchArbiter.eventTimeNs(
                arrivalNs = SystemClock.elapsedRealtimeNanos(),
                uptimeNowMs = SystemClock.uptimeMillis(),
                eventTimeMs = event.eventTime,
            )
        target.onUiEvent(kind, ts)
    }
}
