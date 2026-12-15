package dev.burooj.cockpitradio.calling

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import dev.burooj.cockpitradio.MainActivity
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-273: a Radio call shows Android's ongoing-call notification, as a phone or VoIP call does: call
 * style, the bot's name and face, Hang up, a running timer, a request for the status-bar chip, and a
 * tap that goes back to the call.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class CallNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val face = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)

    private fun resetCalls() { Calls.startAbandoned(); Calls.ended() }
    @Before fun resetCallsBefore() = resetCalls()
    @After fun resetCallsAfter() = resetCalls()

    @Test fun `it is a call-style ongoing call with the bot as the other end`() {
        val n = CallNotification.build(context, "Otto", face, startedAt = 1_000L)

        assertEquals(Notification.CallStyle::class.java.name, n.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals(Notification.CallStyle.CALL_TYPE_ONGOING, n.extras.getInt(Notification.EXTRA_CALL_TYPE))
        val person = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
        assertEquals("Otto", person?.name)
        assertNotNull("the bot's face", person?.icon)
        assertEquals("Otto", n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals(Notification.CATEGORY_CALL, n.category)
        assertTrue("ongoing", n.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test fun `Hang up ends the call through the call service`() {
        val n = CallNotification.build(context, "Otto", face)

        val hangUp = n.extras.getParcelable(Notification.EXTRA_HANG_UP_INTENT, PendingIntent::class.java)
        assertNotNull(hangUp)
        val sent = shadowOf(hangUp).savedIntent
        assertTrue(shadowOf(hangUp).isServiceIntent || shadowOf(hangUp).isForegroundServiceIntent)
        assertEquals(CallService.ACTION_END, sent.action)
        assertEquals(CallService::class.java.name, sent.component?.className)
    }

    @Test fun `tapping it goes back to the call`() {
        val n = CallNotification.build(context, "Otto", face)

        assertTrue(shadowOf(n.contentIntent).isActivityIntent)
        assertEquals(MainActivity::class.java.name, shadowOf(n.contentIntent).savedIntent.component?.className)
    }

    @Test fun `it asks for the status-bar chip and counts the call's time`() {
        val n = CallNotification.build(context, "Otto", face, startedAt = 1_234L)

        assertTrue("promotion asked for", NotificationCompat.isRequestPromotedOngoing(n))
        assertTrue("a running timer", n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals(1_234L, n.`when`)
        assertTrue("promotion needs it uncolorized", !n.extras.getBoolean(Notification.EXTRA_COLORIZED))
    }

    @Test fun `on hold for a phone call it says so`() {
        assertEquals(
            "otherwise the call style's own words",
            "Ongoing call",
            CallNotification.build(context, "Otto", face).extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )

        val held = CallNotification.build(context, "Otto", face, held = true)

        assertEquals("On hold: phone call", held.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    @Test fun `the service shows it from the start, as a phone-call foreground service`() {
        val lookup = CompletableDeferred<String>()
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        try {
            val controller = Robolectric.buildService(CallService::class.java, CallService.startIntent(context, "otto", "Otto", null))
                .create().startCommand(0, 1)
            val service = controller.get()

            val n = shadowOf(service).lastForegroundNotification
            assertEquals(Notification.CallStyle::class.java.name, n.extras.getString(Notification.EXTRA_TEMPLATE))
            val person = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
            assertEquals("Otto", person?.name)
            // PR #55 review (Opus 1): the first notification is built before anything else re-posts it.
            assertNotNull("the bot's face on the first notification", person?.icon)
            assertTrue(
                "type phoneCall",
                service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL != 0,
            )
            controller.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 2)
        } finally {
            lookup.cancel()
            CallService.voiceLookup = ::lookupVoice
        }
    }
}
