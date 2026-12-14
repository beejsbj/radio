package dev.burooj.cockpitradio.calling

import android.content.Intent
import android.view.KeyEvent
import dev.burooj.cockpitradio.call.CallEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** T-273: a headset's button hangs up a Radio call, as it does a phone call. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallButtonsTest {
    private var hungUp = 0
    private val buttons = CallButtons(RuntimeEnvironment.getApplication()) { hungUp++ }

    @After fun close() = buttons.close()

    private fun press(keyCode: Int, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0): Boolean =
        buttons.callback.onMediaButtonEvent(
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(0L, 0L, action, keyCode, repeat)),
        )

    @Test fun `the hook button hangs up, once per press`() {
        assertTrue(press(KeyEvent.KEYCODE_HEADSETHOOK))
        assertTrue("its release is ours too", press(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_UP))
        assertTrue("held down, it repeats", press(KeyEvent.KEYCODE_HEADSETHOOK, repeat = 1))

        assertEquals(1, hungUp)
    }

    @Test fun `a headset's play-pause hangs up too`() {
        assertTrue(press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))

        assertEquals(1, hungUp)
    }

    @Test fun `other keys are left to whoever wants them`() {
        assertFalse(press(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertFalse(press(KeyEvent.KEYCODE_VOLUME_UP))

        assertEquals(0, hungUp)
    }

    @Test fun `the session is live while the call is, and gone after`() {
        assertTrue(buttons.active)

        buttons.close()

        assertFalse(buttons.active)
        assertFalse("a press after the call does nothing", press(KeyEvent.KEYCODE_HEADSETHOOK))
        assertEquals(0, hungUp)
    }
}

/** T-273: after a phone call, a Radio call picks up where it was. */
class CallHoldTest {
    @Test fun `hands-free, the microphone comes back after the phone call`() {
        assertEquals(CallEvent.TalkPressed(9), CallRuntime.afterHold(handsFree = true, micOpen = false, at = 9))
    }

    @Test fun `hands-free with the microphone still open, nothing is pressed (a press would send the turn)`() {
        assertNull(CallRuntime.afterHold(handsFree = true, micOpen = true, at = 9))
    }

    @Test fun `push-to-talk waits for Burooj's press`() {
        assertNull(CallRuntime.afterHold(handsFree = false, micOpen = false, at = 9))
    }
}
