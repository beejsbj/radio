package dev.burooj.cockpitradio.compat

import android.os.Build

/**
 * Tools that cannot work on Android 12 (API 31–32) and must be hidden from MCP clients there.
 *
 * Keep this list in sync with `docs/android-12.md`.
 */
object Android12UnsupportedTools {
    /**
     * Tool names hidden on Android 12. Updated based on platform limits and S10 verification.
     *
     * Currently empty: typing falls back to `ACTION_SET_TEXT`, calls/SMS/media/location/notifications
     * all have Android 12 compatibility shims. Any tool found genuinely unsupported on the S10 is
     * added here and documented in `docs/android-12.md`.
     */
    val UNSUPPORTED_TOOLS: Set<String> = emptySet()

    /** Returns [UNSUPPORTED_TOOLS] when [sdkInt] is Android 12 (API 31–32), else an empty set. */
    fun disabledForDevice(
        sdkInt: Int = Build.VERSION.SDK_INT,
        unsupported: Set<String> = UNSUPPORTED_TOOLS,
    ): Set<String> = if (isAndroid12(sdkInt)) unsupported else emptySet()
}
