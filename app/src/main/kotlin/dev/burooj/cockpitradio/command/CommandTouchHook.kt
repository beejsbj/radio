package dev.burooj.cockpitradio.command

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager

/**
 * Tiny bridge letting `McpAccessibilityService` and `ActionExecutorImpl` connect to Command mode's
 * [TouchArbiter] and [OutsideTouchOverlay] without pulling Command logic into upstream files.
 */
object CommandTouchHook {
    @Volatile
    var arbiter: TouchArbiter? = null

    @Volatile
    var currentPackageProvider: (() -> String?)? = null

    @Volatile
    private var overlay: OutsideTouchOverlay? = null

    fun onServiceConnected(
        context: Context,
        windowManager: WindowManager,
        packageProvider: () -> String?,
    ) {
        currentPackageProvider = packageProvider
        val target = arbiter ?: return
        overlay?.stop()
        overlay = OutsideTouchOverlay(context, windowManager, target).also { it.start() }
    }

    fun onServiceDestroyed() {
        overlay?.stop()
        overlay = null
        currentPackageProvider = null
    }

    fun actionStarted(gesture: Boolean) {
        arbiter?.actionStarted(gesture, SystemClock.elapsedRealtimeNanos())
    }

    fun actionEnded(gesture: Boolean) {
        arbiter?.actionEnded(gesture, tNs = SystemClock.elapsedRealtimeNanos())
    }
}
