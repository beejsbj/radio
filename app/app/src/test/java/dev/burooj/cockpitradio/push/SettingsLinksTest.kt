package dev.burooj.cockpitradio.push

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-221, criterion 4: the setup screen's doorways to the battery settings for Radio and for the
 * ntfy app, including Samsung's own, which only some phones have.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class SettingsLinksTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val links = SettingsLinks(context)

    private fun offer(intent: Intent, pkg: String = "com.android.settings", cls: String = "Screen") {
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = pkg; name = cls } }
        shadowOf(context.packageManager).addResolveInfoForIntent(intent, info)
    }

    @Test fun `Radio's and ntfy's own settings pages are each opened by package`() {
        offer(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null)))
        offer(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", NTFY_PACKAGE, null)))

        assertEquals(context.packageName, links.appDetails().intent!!.data!!.schemeSpecificPart)
        assertEquals(NTFY_PACKAGE, links.distributorApp(NTFY_PACKAGE).intent!!.data!!.schemeSpecificPart)
    }

    @Test fun `Android's battery optimisation list opens when the phone has it`() {
        offer(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, links.batteryOptimisation().intent!!.action)
    }

    @Test fun `Samsung's Never sleeping apps opens through its own battery manager first`() {
        offer(Intent("com.samsung.android.sm.ACTION_START_APP_POWER_MANAGEMENT_SETTING"), "com.samsung.android.lool", "AppPowerManagementActivity")
        offer(Intent("com.samsung.android.sm.ACTION_BATTERY"), "com.samsung.android.lool", "BatteryActivity")

        assertEquals("com.samsung.android.sm.ACTION_START_APP_POWER_MANAGEMENT_SETTING", links.samsungNeverSleeping().intent!!.action)
    }

    @Test fun `without Samsung's app power screen it falls back to Samsung's battery page`() {
        offer(Intent("com.samsung.android.sm.ACTION_BATTERY"), "com.samsung.android.lool", "BatteryActivity")

        assertEquals("com.samsung.android.sm.ACTION_BATTERY", links.samsungNeverSleeping().intent!!.action)
    }

    @Test fun `on a phone that is not a Samsung it falls back to Android's battery list`() {
        offer(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, links.samsungNeverSleeping().intent!!.action)
    }

    @Test fun `a phone with no such screen gets words to look for instead of a dead button`() {
        val link = links.samsungNeverSleeping()

        assertNull(link.intent)
        assertNotNull(link.fallback)
        assertEquals(false, links.open(link))
    }
}
