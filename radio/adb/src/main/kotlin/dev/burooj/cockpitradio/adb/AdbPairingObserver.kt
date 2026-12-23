package dev.burooj.cockpitradio.adb

import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight bridge allowing the app's accessibility service to forward visible text nodes
 * ONLY while a pairing session is actively waiting for a Wireless debugging pairing code.
 */
object AdbPairingObserver {
    private val listener = AtomicReference<((packageName: String?, texts: List<String>) -> Unit)?>(null)

    fun isActive(): Boolean = listener.get() != null

    fun setListener(onWindowTexts: ((packageName: String?, texts: List<String>) -> Unit)?) {
        listener.set(onWindowTexts)
    }

    fun onWindowTexts(
        packageName: String?,
        texts: List<String>,
    ) {
        listener.get()?.invoke(packageName, texts)
    }
}
