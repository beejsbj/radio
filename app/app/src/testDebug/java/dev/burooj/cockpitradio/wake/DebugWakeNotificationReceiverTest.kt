package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** T-293 part 3: the device recipes see Radio's own wake notification through this probe, never through the shade. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DebugWakeNotificationReceiverTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    private fun probe(what: String? = null): String {
        ShadowLog.clear()
        DebugWakeNotificationReceiver().onReceive(context, Intent().apply { if (what != null) putExtra("do", what) })
        return ShadowLog.getLogsForTag("RadioWakeProbe").single().msg
    }

    @Test
    fun `it says whether the wake notification is shown, and whether it says listening`() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals("wake-notification-shown=false listening=false", probe())

        manager.notify(QuickStart.NOTIFICATION_ID, QuickStart.notification(context, "Listening for wake phrases"))

        assertEquals("wake-notification-shown=true listening=true", probe())
    }

    @Test
    fun `a swipe takes the notification away`() {
        manager.notify(QuickStart.NOTIFICATION_ID, QuickStart.notification(context, "Ready"))

        assertEquals("wake-notification-swiped=true", probe("swipe"))

        assertEquals("wake-notification-shown=false listening=false", probe())
    }
}
