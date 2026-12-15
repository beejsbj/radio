package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.feel.FeelStore
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * PR #8, round 3 (Haiku): wake listening holds the microphone only while its notification can be seen, because that
 * notification is what says the microphone is open, and Android's indicator alone is not enough of a promise. If
 * Burooj blocks the "Quick start" channel or the app's notifications, Radio stops listening and says why on the Feel page.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class QuickStartBlockedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @org.junit.After
    fun resetSetting() {
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.WithHeadset) }
    }

    @Before
    fun granted() {
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @Test
    fun `with notifications allowed and the channel never touched nothing is blocked`() {
        assertNull(QuickStart.blockedReason(context))
    }

    @Test
    fun `the app's notifications turned off block wake listening, and the reason says so`() {
        shadowOf(manager).setNotificationsEnabled(false)

        val reason = QuickStart.blockedReason(context)

        assertNotNull(reason)
        assertTrue(reason!!, "notifications" in reason)
    }

    @Test
    fun `the Quick start channel blocked blocks wake listening, and the reason names it`() {
        manager.createNotificationChannel(NotificationChannel("quick_start", "Quick start", NotificationManager.IMPORTANCE_NONE))

        val reason = QuickStart.blockedReason(context)

        assertNotNull(reason)
        assertTrue(reason!!, "Quick start" in reason)
    }

    @Test
    fun `the Quick start channel turned down to silent is not blocked`() {
        manager.createNotificationChannel(NotificationChannel("quick_start", "Quick start", NotificationManager.IMPORTANCE_MIN))

        assertNull(QuickStart.blockedReason(context))
    }

    @Test
    fun `the service is not started for wake phrases while the notification is blocked`() {
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Always) }
        shadowOf(manager).setNotificationsEnabled(false)

        WakeStarter.sync(context, inFront = true)

        assertNull("no wake service while blocked", shadowOf(context as android.app.Application).nextStartedService)
    }

    @Test
    fun `the service is started once the notification is allowed`() {
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Always) }

        WakeStarter.sync(context, inFront = true)

        assertNotNull(shadowOf(context as android.app.Application).nextStartedService)
    }
}
