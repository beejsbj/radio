package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.feel.FeelStore
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * PR #8 rounds 3 and 4 (Haiku, Opus): wake listening never holds the microphone without its notification, so the
 * service watches for the notification being blocked or swiped away while it runs, not only at its next event.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class WakeServiceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val app get() = context as Application
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private var controller: ServiceController<WakeService>? = null

    @Before
    fun running() {
        Calls.startAbandoned(); Calls.ended()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Always) }
    }

    @After
    fun stopped() {
        controller?.let { runCatching { it.destroy() } }
        controller = null
        // The Feel setting is the process's; leaving Always on would reach the next class (PR #8, round 5).
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.WithHeadset) }
        shadowOf(manager).setNotificationsEnabled(true)
    }

    private fun start(): ServiceController<WakeService> =
        Robolectric.buildService(WakeService::class.java, Intent(context, WakeService::class.java)).create().startCommand(0, 1)
            .also { controller = it }
            // The service's first refreshes (the settings and calls flows) arrive on the main looper: let them in
            // before a test blocks anything, or one of them, not the broadcast under test, would stop the service.
            .also { shadowOf(Looper.getMainLooper()).idle() }

    private fun block(channel: Boolean) {
        if (channel) {
            manager.deleteNotificationChannel("quick_start")
            manager.createNotificationChannel(NotificationChannel("quick_start", "Quick start", NotificationManager.IMPORTANCE_NONE))
        } else {
            shadowOf(manager).setNotificationsEnabled(false)
        }
    }

    private fun send(action: String) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a running service stays up while the notification is allowed`() {
        val service = start().get()

        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    // Item 1 (round 4): Android says the channel was blocked; the service need not wait for its next event.
    @Test
    fun `the Quick start channel blocked while the service runs stops it at once`() {
        val service = start().get()
        block(channel = true)

        send(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)

        assertTrue("the service stopped, so the microphone is released", shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `the app's notifications blocked while the service runs stops it at once`() {
        val service = start().get()
        block(channel = false)

        send(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)

        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    // Item 2 (round 4): refresh itself looks at the block, with no broadcast to help.
    @Test
    fun `a block found by the next refresh stops the service`() {
        val controller = start()
        block(channel = true)

        controller.startCommand(0, 2)

        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
    }

    // Item 3 (round 4): from Android 14 the ongoing notification can be swiped away, and listening would go on unseen.
    @Test
    fun `the notification swiped away while the service runs comes straight back`() {
        start()
        manager.cancel(QuickStart.NOTIFICATION_ID)
        assertNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))

        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))

        assertNotNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))
    }

    // Round 5 (Opus, Haiku): with nothing listening the notification is only the lock-screen button, and a swipe stands.
    @Test
    fun `the notification swiped away with no wake service running stays away`() {
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Off) }

        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))

        assertNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))
    }

    @Test
    fun `the notification swiped away after wake listening was switched off stays away, and never says it is listening`() {
        val service = start().get()
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Off) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the service stopped itself", shadowOf(service).isStoppedBySelf)
        manager.cancel(QuickStart.NOTIFICATION_ID)

        // The swipe comes between stopSelf() and onDestroy().
        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))

        assertNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))
    }

    @Test
    fun `the notification carries the delete intent that brings it back`() {
        val notification = QuickStart.notification(context, "Ready")

        assertNotNull(notification.deleteIntent)
    }
}
