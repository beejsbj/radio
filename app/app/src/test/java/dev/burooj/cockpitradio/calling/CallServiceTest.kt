package dev.burooj.cockpitradio.calling

import android.content.Intent
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The call's foreground service never outlives the call (Sonnet's review, finding 6). */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class CallServiceTest {
    private fun deliver(action: String): CallService =
        Robolectric.buildService(CallService::class.java, Intent().setAction(action)).create().startCommand(0, 1).get()

    @Test fun `a stray Talk with no call running leaves no foreground service behind`() {
        assertNull(Calls.current.value)

        val service = deliver(CallService.ACTION_TALK)

        assertTrue("stopped itself", shadowOf(service).isStoppedBySelf)
        assertTrue("its notification is gone", shadowOf(service).isForegroundStopped)
    }

    @Test fun `an End call with no call running leaves no foreground service behind`() {
        val service = deliver(CallService.ACTION_END)

        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
    }

    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun `the call button hands the bot's voice to the service so the call needn't wait for the bot list`() {
        val intent = CallService.startIntent(context, "otto", "Otto", "am_michael")

        assertEquals(CallService.ACTION_START, intent.action)
        assertEquals("am_michael", intent.getStringExtra(CallService.EXTRA_VOICE))
    }

    @Test fun `a bot with no voice is handed over as the engine default, not looked up again`() {
        val intent = CallService.startIntent(context, "a-new-bot", "A new bot", "")

        assertTrue(intent.hasExtra(CallService.EXTRA_VOICE))
        assertEquals("", intent.getStringExtra(CallService.EXTRA_VOICE))
    }

    @Test fun `a start with no voice (adb, proofs) leaves the voice to be looked up`() {
        assertFalse(CallService.startIntent(context, "otto", "Otto", null).hasExtra(CallService.EXTRA_VOICE))
    }
}
