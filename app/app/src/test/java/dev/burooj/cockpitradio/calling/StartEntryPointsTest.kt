package dev.burooj.cockpitradio.calling

import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Looper
import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.wake.QuickStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    private fun holdAssistantRole() = shadowOf(context.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_ASSISTANT)

    private val app get() = shadowOf(context as android.app.Application)

    @Test
    fun `the assist activity starts a call with the default bot, from the assistant, when Radio holds the role`() {
        holdAssistantRole()
        val assist = Intent(Intent.ACTION_ASSIST).setClassName(context, StartCallActivity::class.java.name)

        val activity = Robolectric.buildActivity(StartCallActivity::class.java, assist).setup().get()

        val started = app.nextStartedService
        assertNotNull("a call was asked for", started)
        assertEquals(CallService.ACTION_START, started.action)
        assertEquals("otto", started.getStringExtra(CallService.EXTRA_BOT))
        assertEquals(Source.Assistant.id, started.getStringExtra(CallService.EXTRA_SOURCE))
        assertTrue("and it went away", activity.isFinishing)
    }

    @Test
    fun `a headset's voice button starts the call too, when Radio holds the role`() {
        holdAssistantRole()
        val voice = Intent(Intent.ACTION_VOICE_COMMAND).setClassName(context, StartCallActivity::class.java.name)

        Robolectric.buildActivity(StartCallActivity::class.java, voice).setup()

        assertEquals(Source.Assistant.id, app.nextStartedService.getStringExtra(CallService.EXTRA_SOURCE))
    }

    // PR #37 round 2: the exported entry is for the assistant gestures, and only for Radio as the assistant.
    @Test
    fun `an assist action reaching Radio when it is not the assistant starts no call, and shows Radio instead`() {
        val assist = Intent(Intent.ACTION_ASSIST).setClassName(context, StartCallActivity::class.java.name)

        val activity = Robolectric.buildActivity(StartCallActivity::class.java, assist).setup().get()

        assertNull("no call was asked for", app.nextStartedService)
        assertEquals(MainActivity::class.java.name, app.nextStartedActivity.component?.className)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `another app's own action sent to the exported entry starts no call, even when Radio holds the role`() {
        holdAssistantRole()
        for (action in listOf("dev.burooj.cockpitradio.action.TILE_START_CALL", Intent.ACTION_VIEW, Intent.ACTION_MAIN, null)) {
            val other = Intent().setClassName(context, StartCallActivity::class.java.name).apply { if (action != null) setAction(action) }

            Robolectric.buildActivity(StartCallActivity::class.java, other).setup()

            assertNull("action $action", app.nextStartedService)
        }
    }

    @Test
    fun `with a call already open the assistant key brings its screen forward and starts nothing`() {
        holdAssistantRole()
        Calls.startAccepted()
        try {
            val assist = Intent(Intent.ACTION_ASSIST).setClassName(context, StartCallActivity::class.java.name)

            Robolectric.buildActivity(StartCallActivity::class.java, assist).setup()

            assertNull(app.nextStartedService)
            assertEquals(MainActivity::class.java.name, app.nextStartedActivity.component?.className)
        } finally {
            Calls.startAbandoned()
        }
    }

    @Test
    fun `the tile has an entry of its own that no other app can start`() {
        val info = packages.getActivityInfo(android.content.ComponentName(context, TileStartActivity::class.java), 0)

        assertFalse("not exported", info.exported)
        assertTrue(info.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        val filters = packages.queryIntentActivities(Intent(Intent.ACTION_ASSIST).setPackage(context.packageName), 0).map { it.activityInfo.name }
        assertFalse("it is not an assist target", TileStartActivity::class.java.name in filters)
    }

    @Test
    fun `the tile's press starts the same call, as the tile, without the assistant role`() {
        val tile = Intent(context, TileStartActivity::class.java)

        val activity = Robolectric.buildActivity(TileStartActivity::class.java, tile).setup().get()

        val started = app.nextStartedService
        assertEquals(CallService.ACTION_START, started.action)
        assertEquals("otto", started.getStringExtra(CallService.EXTRA_BOT))
        assertEquals(Source.Tile.id, started.getStringExtra(CallService.EXTRA_SOURCE))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `the tile's entry with a start still looking up its voice starts nothing more`() {
        Calls.startAccepted()
        try {
            Robolectric.buildActivity(TileStartActivity::class.java, Intent(context, TileStartActivity::class.java)).setup()

            assertNull(app.nextStartedService)
        } finally {
            Calls.startAbandoned()
        }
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

    // PR #37 round 2: a stranger who picks up a locked phone must not be able to open the microphone by
    // pressing a button on the lock screen. Android's own default is "the OS decides", which is no promise.
    @Test
    fun `the lock-screen button needs the phone unlocked`() {
        val action = QuickStart.notification(context, "Ready").actions.single()

        assertTrue("the action asks Android to require authentication", action.isAuthenticationRequired)
    }

    // T-293 (CodeRabbit a, PR #8): the tile keeps the name it is added under in the tile editor, lit or not.
    @Test
    fun `the tile is labelled Radio call whether a call is open or not`() {
        val tile = Robolectric.setupService(CallTileService::class.java)
        try {
            tile.onStartListening()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
            assertEquals(context.getString(R.string.tile_label), tile.qsTile.label)

            Calls.startAccepted()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(Tile.STATE_ACTIVE, tile.qsTile.state)
            assertEquals(context.getString(R.string.tile_label), tile.qsTile.label)
        } finally {
            tile.onStopListening()
            Calls.startAbandoned()
        }
    }

    @Test
    fun `Radio reads whether it holds the assistant role, and never asks for it`() {
        val roles = shadowOf(context.getSystemService(RoleManager::class.java))
        assertFalse(AssistantRole.isHeld(context))

        roles.addHeldRole(RoleManager.ROLE_ASSISTANT)

        assertTrue(AssistantRole.isHeld(context))
    }
}
