package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.calling.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-230: a call whose speech models failed says so, instead of staying on "Getting voice ready". */
class CallStatusLineTest {
    @Test fun `a failed voice is not shown as still getting ready`() {
        val line = statusLine(CallPhase.VoiceFailed, "Otto")
        assertTrue(line, line.startsWith("The voice didn't load."))
        assertFalse(line, line.contains("Getting voice ready"))
        assertFalse("nothing to wait for", line.contains("download carries on"))
    }

    @Test fun `a download in progress still says so`() {
        assertEquals("Getting voice ready… 40%\nThe download carries on if you end the call.", statusLine(CallPhase.Preparing(40), "Otto"))
    }
}
