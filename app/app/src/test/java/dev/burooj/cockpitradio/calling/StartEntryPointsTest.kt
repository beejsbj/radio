package dev.burooj.cockpitradio.calling

import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.wake.QuickStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-220: the ways into a call, as the merged manifest and the entry points declare them. Run under
 * Robolectric, which reads the app's real `AndroidManifest.xml`. What needs a phone (the side key, the
 * tile on screen, the lock screen) is in `docs/proof/T-220`.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class StartEntryPointsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val packages: PackageManager get() = context.packageManager

    @Test
    fun `Radio handles ACTION_ASSIST, so it qualifies for the assistant role`() {
        val resolved = packages.queryIntentActivities(Intent(Intent.ACTION_ASSIST).setPackage(context.packageName), 0)

        assertEquals(listOf(".calling.StartCallActivity"), resolved.map { it.activityInfo.name.removePrefix("dev.burooj.cockpitradio") })
        assertTrue("an assist action must be exported", resolved.single().activityInfo.exported)
    }

    @Test
    fun `a headset's or car's voice button reaches Radio too`() {
        val resolved = packages.queryIntentActivities(Intent(Intent.ACTION_VOICE_COMMAND).setPackage(context.packageName), 0)

        assertEquals(1, resolved.size)
        assertEquals("dev.burooj.cockpitradio.calling.StartCallActivity", resolved.single().activityInfo.name)
    }

    @Test
    fun `the assist activity leaves no trace in recents and keeps no task of its own`() {
        val info = packages.getActivityInfo(android.content.ComponentName(context, StartCallActivity::class.java), 0)

        assertTrue(info.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertTrue(info.flags and android.content.pm.ActivityInfo.FLAG_NO_HISTORY != 0)
    }

    @Test
    fun `the quick-settings tile is a tile service that only the system may bind`() {
        val tile = packages.queryIntentServices(Intent("android.service.quicksettings.action.QS_TILE").setPackage(context.packageName), 0)

        assertEquals("dev.burooj.cockpitradio.calling.CallTileService", tile.single().serviceInfo.name)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.single().serviceInfo.permission)
    }

    @Test
    fun `the wake service is a microphone service and nobody else can start it`() {
        val info = packages.getServiceInfo(android.content.ComponentName(context, dev.burooj.cockpitradio.wake.WakeService::class.java), 0)

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, info.foregroundServiceType)
        assertFalse(info.exported)
    }

    @Test
    fun `the assist activity starts a call with the default bot, from the assistant`() {
        val assist = Intent(Intent.ACTION_ASSIST).setClassName(context, StartCallActivity::class.java.name)

        val activity = Robolectric.buildActivity(StartCallActivity::class.java, assist).setup().get()

        val started = shadowOf(context as android.app.Application).nextStartedService
        assertNotNull("a call was asked for", started)
        assertEquals(CallService.ACTION_START, started.action)
        assertEquals("otto", started.getStringExtra(CallService.EXTRA_BOT))
        assertEquals(Source.Assistant.id, started.getStringExtra(CallService.EXTRA_SOURCE))
        assertTrue("and it went away", activity.isFinishing)
    }

    @Test
    fun `the tile's press starts the same call, as the tile`() {
        val tile = Intent(context, StartCallActivity::class.java).setAction(StartCallActivity.ACTION_TILE)

        Robolectric.buildActivity(StartCallActivity::class.java, tile).setup()

        val started = shadowOf(context as android.app.Application).nextStartedService
        assertEquals(CallService.ACTION_START, started.action)
        assertEquals(Source.Tile.id, started.getStringExtra(CallService.EXTRA_SOURCE))
    }

    @Test
    fun `the lock-screen button is on a public notification and starts a call with the default bot`() {
        val notification = QuickStart.notification(context, "Ready")

        assertEquals(android.app.Notification.VISIBILITY_PUBLIC, notification.visibility)
        val action = notification.actions.single()
        assertEquals("Start call", action.title.toString())
        val sent = shadowOf(action.actionIntent).savedIntent
        assertEquals(CallService.ACTION_START, sent.action)
        assertEquals("otto", sent.getStringExtra(CallService.EXTRA_BOT))
        assertEquals(Source.Notification.id, sent.getStringExtra(CallService.EXTRA_SOURCE))
        assertTrue("it starts a service, which Android allows from a notification", shadowOf(action.actionIntent).isForegroundService)
    }

    @Test
    fun `Radio reads whether it holds the assistant role, and never asks for it`() {
        val roles = shadowOf(context.getSystemService(RoleManager::class.java))
        assertFalse(AssistantRole.isHeld(context))

        roles.addHeldRole(RoleManager.ROLE_ASSISTANT)

        assertTrue(AssistantRole.isHeld(context))
    }
}
