package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the runtime tells the engine when the cues switch is read (Opus 6 on a0b8a54). */
class CuesSwitchTest {
    @Test
    fun `a flip is told with the rest of the settings as they were`() {
        val now = CallSettings(handsFree = true, cues = true, pauseMs = 900)
        assertEquals(now.copy(cues = false), CallRuntime.settingsWithCues(now, on = false))
    }

    // The switch is read again as soon as the runtime starts listening to it, so a flip between
    // building the call and starting it is told; the value it already has is not told twice.
    @Test
    fun `the value the engine already has is nothing to tell it`() {
        assertNull(CallRuntime.settingsWithCues(CallSettings(cues = true), on = true))
        assertNull(CallRuntime.settingsWithCues(CallSettings(cues = false), on = false))
    }
}
