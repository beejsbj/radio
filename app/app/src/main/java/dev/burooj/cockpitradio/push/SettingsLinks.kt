package dev.burooj.cockpitradio.push

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log

/**
 * Doorways into the phone's own settings that decide whether Radio and the ntfy app may run in the
 * background. Android's own screens are standard; Samsung's "Never sleeping apps" list is not, so it
 * has several candidate screens, tried in order, and a plain-words fallback when none opens.
 */
class SettingsLinks(private val context: Context) {
    /**
     * Where one doorway leads. [candidates] are the screens this phone has for it, best first; empty when it has none.
     * A phone that has a screen can still refuse to start it (Android 17 does for Samsung's), so [open] tries them in
     * turn. [orOwnSettings]: when none opens, Radio's own app-settings page opens instead.
     */
    data class Link(val label: String, val candidates: List<Intent>, val fallback: String, val orOwnSettings: Boolean = false) {
        /** The best screen, or null when this phone has none. */
        val intent: Intent? get() = candidates.firstOrNull()
    }

    private fun resolves(intent: Intent) = context.packageManager.resolveActivity(intent, 0) != null

    private fun resolvable(vararg candidates: Intent): List<Intent> = candidates.filter { resolves(it) }

    /** Radio's own page in Settings > Apps: notifications, battery, permissions. */
    fun appDetails(packageName: String = context.packageName) = Link(
        "App settings",
        resolvable(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))),
        "Settings > Apps > Radio",
    )

    /** Android's battery optimisation list, where an app can be set to Unrestricted or not optimised. */
    fun batteryOptimisation() = Link(
        "Battery optimisation",
        resolvable(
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
        resolvable(
            Intent("com.samsung.android.sm.ACTION_START_APP_POWER_MANAGEMENT_SETTING"),
            Intent("com.samsung.android.sm.ACTION_BATTERY"),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        ),
        "Settings > Battery > Background usage limits > Never auto sleeping apps",
        orOwnSettings = true,
    )

    /** The notification settings of the ntfy app, where its own battery setting also lives. */
    fun distributorApp(packageName: String) = appDetails(packageName)

    /** How an attempt to open a [Link] ended: its screen, Radio's own settings page instead, or nothing. */
    enum class Opening { Opened, OwnSettings, Failed }

    /**
     * Opens the first of [link]'s screens that Android lets Radio start, and if none is, its [Link.orOwnSettings] page.
     * Android may refuse a screen it resolved (a SecurityException: Samsung's list on Android 17 needs a permission
     * Radio can't hold) or have lost it (ActivityNotFoundException): either way the next one is tried.
     */
    fun open(link: Link): Opening {
        if (link.candidates.any { start(it) }) return Opening.Opened
        if (link.orOwnSettings && appDetails().candidates.any { start(it) }) return Opening.OwnSettings
        return Opening.Failed
    }

    /** One line to show when [opening] was not the screen asked for, saying where to look; null when it was. */
    fun hint(link: Link, opening: Opening): String? =
        if (opening == Opening.OwnSettings) "Opened Radio's settings instead. Look for: ${link.fallback}" else null

    private fun start(intent: Intent): Boolean = try {
        context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        // A screen Android refused (SecurityException) or doesn't have (ActivityNotFoundException) is the ordinary case.
        Log.i(TAG, "couldn't open ${intent.action}: ${e::class.java.simpleName}")
        false
    }

    private companion object {
        const val TAG = "CockpitRadioSettings"
    }
}
