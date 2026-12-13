package dev.burooj.cockpitradio.push

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Doorways into the phone's own settings that decide whether Radio and the ntfy app may run in the
 * background. Android's own screens are standard; Samsung's "Never sleeping apps" list is not, so it
 * has several candidate screens, tried in order, and a plain-words fallback when none opens.
 */
class SettingsLinks(private val context: Context) {
    /** Where one doorway leads. [intent] is null when this phone has no such screen. */
    data class Link(val label: String, val intent: Intent?, val fallback: String)

    private fun resolves(intent: Intent) = context.packageManager.resolveActivity(intent, 0) != null

    private fun first(vararg candidates: Intent): Intent? = candidates.firstOrNull { resolves(it) }

    /** Radio's own page in Settings > Apps: notifications, battery, permissions. */
    fun appDetails(packageName: String = context.packageName) = Link(
        "App settings",
        first(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))),
        "Settings > Apps > Radio",
    )

    /** Android's battery optimisation list, where an app can be set to Unrestricted or not optimised. */
    fun batteryOptimisation() = Link(
        "Battery optimisation",
        first(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
        ),
        "Settings > Battery > Background usage limits",
    )

    /**
     * Samsung's "Never sleeping apps" list, which keeps an app from being put to sleep after a few
     * days unused (its own battery manager, on top of Android's). Falls back to Samsung's battery
     * screen, then to Android's battery list.
     */
    // shortcut: no direct link to Samsung's list on Android 11+ (its component cannot be resolved without <queries>); falls back to Android's battery list. Upgrade with a <queries> entry if it matters.
    fun samsungNeverSleeping() = Link(
        "Never sleeping apps",
        first(
            Intent("com.samsung.android.sm.ACTION_START_APP_POWER_MANAGEMENT_SETTING"),
            Intent("com.samsung.android.sm.ACTION_BATTERY"),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        ),
        "Settings > Battery > Background usage limits > Never auto sleeping apps",
    )

    /** The notification settings of the ntfy app, where its own battery setting also lives. */
    fun distributorApp(packageName: String) = appDetails(packageName)

    fun open(link: Link): Boolean {
        val intent = link.intent ?: return false
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }
}
