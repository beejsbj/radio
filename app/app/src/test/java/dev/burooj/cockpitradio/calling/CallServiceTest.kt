package dev.burooj.cockpitradio.calling

import android.content.Intent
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
}
