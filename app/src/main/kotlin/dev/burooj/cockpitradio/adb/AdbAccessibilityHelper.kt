package dev.burooj.cockpitradio.adb

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Forwards visible text from the active accessibility window to [AdbPairingObserver]
 * ONLY while a pairing session is active.
 */
object AdbAccessibilityHelper {
    private const val MAX_NODES = 128

    /**
     * Takes a lazy [rootProvider] so `rootInActiveWindow` is never evaluated when no pairing
     * session is active.
     */
    fun inspectIfPairing(rootProvider: () -> AccessibilityNodeInfo?) {
        if (!AdbPairingObserver.isActive()) return
        val root = rootProvider() ?: return
        val pkg = root.packageName?.toString()
        if (pkg != PairingCodeExtractor.SETTINGS_PACKAGE) return
        val texts = mutableListOf<String>()
        collectTexts(root, texts)
        AdbPairingObserver.onWindowTexts(pkg, texts)
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
    ) {
        if (node == null || out.size >= MAX_NODES) return
        node.text
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let(out::add)
        node.contentDescription
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let(out::add)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectTexts(child, out)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
    }
}
