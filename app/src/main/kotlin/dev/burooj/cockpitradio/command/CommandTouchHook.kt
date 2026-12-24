package dev.burooj.cockpitradio.command

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager

/**
 * Tiny bridge letting `McpAccessibilityService` and `ActionExecutorImpl` connect to Command mode's
 * [TouchArbiter] and [OutsideTouchOverlay] without pulling Command logic into upstream files.
 *
 * Handles either initialization order (service before Hilt or Hilt before service).
 */
object CommandTouchHook {
    @Volatile
    var arbiter: TouchArbiter? = null
        private set

    @Volatile
    var currentPackageProvider: (() -> String?)? = null

    @Volatile
    private var serviceContext: Context? = null

    @Volatile
    private var serviceWindowManager: WindowManager? = null

    @Volatile
    private var overlay: OutsideTouchOverlay? = null

    @Synchronized
    fun attachArbiter(target: TouchArbiter) {
        arbiter = target
        tryStartOverlay()
    }

    @Synchronized
    fun onServiceConnected(
        context: Context,
        windowManager: WindowManager,
        packageProvider: () -> String?,
    ) {
        serviceContext = context
        serviceWindowManager = windowManager
        currentPackageProvider = packageProvider
        tryStartOverlay()
    }

    @Synchronized
    fun onServiceDestroyed() {
        overlay?.stop()
        overlay = null
        serviceContext = null
        serviceWindowManager = null
        currentPackageProvider = null
    }

    private fun tryStartOverlay() {
        val ctx = serviceContext ?: return
        val wm = serviceWindowManager ?: return
        val target = arbiter ?: return
        overlay?.stop()
        overlay = OutsideTouchOverlay(ctx, wm, target).also { it.start() }
    }

    fun actionStarted(gesture: Boolean) {
        arbiter?.actionStarted(gesture, SystemClock.elapsedRealtimeNanos())
    }

    fun actionEnded(gesture: Boolean) {
        arbiter?.actionEnded(gesture, tNs = SystemClock.elapsedRealtimeNanos())
    }
}
