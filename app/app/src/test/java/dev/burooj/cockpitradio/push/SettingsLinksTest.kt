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
        assertEquals(SettingsLinks.Opening.Failed, links.open(link))
    }

    // T-271: on Android 17 the S23+ resolves Samsung's screen but refuses to start it (SecurityException: Permission
    // Denial ... requires READ_SEARCH_INDEXABLES), and Radio gave up there without trying the next screen.
    private val powerManagement = "com.samsung.android.sm.ACTION_START_APP_POWER_MANAGEMENT_SETTING"
    private val samsungBattery = "com.samsung.android.sm.ACTION_BATTERY"

    /** A context whose startActivity refuses the screens in [refusing] the way Android does, and records the rest. */
    private class Refusing(base: Context, private val refusing: Map<String, () -> Exception>) : android.content.ContextWrapper(base) {
        val started = mutableListOf<Intent>()
        override fun startActivity(intent: Intent) {
            refusing[intent.action]?.let { throw it() }
            started += intent
        }
    }

    private fun samsungScreens() {
        offer(Intent(powerManagement), "com.samsung.android.lool", "AppPowerManagementActivity")
        offer(Intent(samsungBattery), "com.samsung.android.lool", "BatteryActivity")
        offer(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        offer(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null)))
    }

    @Test fun `a screen Android refuses to start falls through to the next one`() {
        samsungScreens()
        val phone = Refusing(context, mapOf(powerManagement to { SecurityException("Permission Denial: requires READ_SEARCH_INDEXABLES") }))
        val links = SettingsLinks(phone)

        assertEquals(SettingsLinks.Opening.Opened, links.open(links.samsungNeverSleeping()))
        assertEquals(listOf(samsungBattery), phone.started.map { it.action })
    }

    @Test fun `a screen that is missing falls through to the next one`() {
        samsungScreens()
        val phone = Refusing(context, mapOf(
            powerManagement to { android.content.ActivityNotFoundException("no such screen") },
            samsungBattery to { SecurityException("refused") },
        ))
        val links = SettingsLinks(phone)

        assertEquals(SettingsLinks.Opening.Opened, links.open(links.samsungNeverSleeping()))
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), phone.started.map { it.action })
    }

    @Test fun `when every screen fails Radio's own settings page opens, with a hint on where to look`() {
        samsungScreens()
        val phone = Refusing(context, mapOf(
            powerManagement to { SecurityException("refused") },
            samsungBattery to { SecurityException("refused") },
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS to { android.content.ActivityNotFoundException("gone") },
        ))
        val links = SettingsLinks(phone)
        val link = links.samsungNeverSleeping()

        val opening = links.open(link)

        assertEquals(SettingsLinks.Opening.OwnSettings, opening)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, phone.started.single().action)
        assertEquals(context.packageName, phone.started.single().data!!.schemeSpecificPart)
        val hint = links.hint(link, opening)!!
        assertEquals(true, "Never auto sleeping apps" in hint)
        assertEquals("one line", false, '\n' in hint)
    }

    @Test fun `a screen that opened needs no hint`() {
        samsungScreens()
        val links = SettingsLinks(Refusing(context, emptyMap()))
        val link = links.samsungNeverSleeping()

        assertNull(links.hint(link, links.open(link)))
    }

    @Test fun `when even Radio's own settings page fails, nothing opens and nothing is claimed`() {
        samsungScreens()
        val everything = mapOf<String, () -> Exception>(
            powerManagement to { SecurityException("refused") },
            samsungBattery to { SecurityException("refused") },
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS to { SecurityException("refused") },
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS to { android.content.ActivityNotFoundException("gone") },
        )
        val links = SettingsLinks(Refusing(context, everything))

        assertEquals(SettingsLinks.Opening.Failed, links.open(links.samsungNeverSleeping()))
    }
}
