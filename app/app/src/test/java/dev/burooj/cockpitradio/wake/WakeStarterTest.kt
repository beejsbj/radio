package dev.burooj.cockpitradio.wake

import dev.burooj.cockpitradio.call.WakeListening
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-293 (CodeRabbit b, PR #8): the Feel page asks for the microphone only from the wake-phrase control. */
class WakeStarterTest {
    @Test
    fun `turning wake phrases on without the microphone asks for it`() {
        assertTrue(WakeStarter.asksForMic(WakeListening.Off, WakeListening.WithHeadset, micAllowed = false))
        assertTrue(WakeStarter.asksForMic(WakeListening.WithHeadset, WakeListening.Always, micAllowed = false))
    }

    @Test
    fun `another Feel edit while wake phrases are on asks for nothing`() {
        // Picking Push-to-talk, or moving the pause slider, leaves the wake setting as it was.
        assertFalse(WakeStarter.asksForMic(WakeListening.WithHeadset, WakeListening.WithHeadset, micAllowed = false))
        assertFalse(WakeStarter.asksForMic(WakeListening.Always, WakeListening.Always, micAllowed = false))
    }

    @Test
    fun `with the microphone allowed, or wake phrases off, nothing is asked`() {
        assertFalse(WakeStarter.asksForMic(WakeListening.Off, WakeListening.Always, micAllowed = true))
        assertFalse(WakeStarter.asksForMic(WakeListening.Always, WakeListening.Off, micAllowed = false))
    }
}
