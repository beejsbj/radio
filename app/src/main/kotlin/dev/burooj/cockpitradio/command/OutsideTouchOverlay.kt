package dev.burooj.cockpitradio.command

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * A5: Tiny 1x1 translucent accessibility overlay using `FLAG_WATCH_OUTSIDE_TOUCH`.
 *
 * On Android 12, a plain finger tap on empty space emits no accessibility click/scroll event,
 * while auto-scrolling lists emit scroll events with no user finger. Watching `ACTION_OUTSIDE`
 * catches every real touch anywhere on screen while ignoring self-scrolling UI.
 *
 * Attached ONLY while a Command job is active (`arbiter.jobActive`).
 */
class OutsideTouchOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val arbiter: TouchArbiter,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var attached = false

    private val jobStateListener =
        TouchArbiter.JobStateListener { active ->
            mainHandler.post {
                if (active) show() else hide()
            }
        }

    fun start() {
        arbiter.addJobStateListener(jobStateListener)
        mainHandler.post {
            if (arbiter.jobActive) show()
        }
    }

    fun stop() {
        arbiter.removeJobStateListener(jobStateListener)
        mainHandler.post { hide() }
    }

    private fun show() {
        if (attached) return
        val watchView =
            View(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        val ts =
                            TouchArbiter.eventTimeNs(
                                arrivalNs = SystemClock.elapsedRealtimeNanos(),
                                uptimeNowMs = SystemClock.uptimeMillis(),
                                eventTimeMs = event.eventTime,
                            )
                        arbiter.onUserTouch(ts, cause = "touch")
                    }
                    false
                }
            }
        val params =
            WindowManager
                .LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
        try {
            windowManager.addView(watchView, params)
            view = watchView
            attached = true
        } catch (e: Exception) {
            Log.w(TAG, "could not attach outside-touch overlay: ${e.javaClass.simpleName}")
        }
    }

    private fun hide() {
        if (!attached) return
        val v = view
        view = null
        attached = false
        if (v != null) {
            runCatching { windowManager.removeView(v) }
        }
    }

    private companion object {
        const val TAG = "OutsideTouchOverlay"
    }
}
