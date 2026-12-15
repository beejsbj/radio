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

    // PR #39 round 2: the download stops when Wi-Fi drops, so "carries on" is only true on a network that allows it.
    @Test fun `a download in progress says it carries on only while the network allows it`() {
        assertEquals(
            "Getting voice ready… 40%\nThe download carries on if you end the call, unless Wi-Fi drops.",
            statusLine(CallPhase.Preparing(40), "Otto"),
        )
    }

    @Test fun `a download that paused because Wi-Fi dropped says so, not just asks`() {
        val line = statusLine(CallPhase.NeedsDownloadConsent(100, mobile = true, paused = true), "Otto")
        assertEquals("Wi-Fi dropped, so the download paused.\nAbout 100 MB left, on mobile data. Carry on?", line)
    }

    @Test fun `a first ask on a metered network still reads as before`() {
        assertEquals("Download about 330 MB on mobile data?", statusLine(CallPhase.NeedsDownloadConsent(330, mobile = true), "Otto"))
        assertEquals("Download about 330 MB on this metered network?", statusLine(CallPhase.NeedsDownloadConsent(330, mobile = false), "Otto"))
    }

    @Test fun `a pause on a metered wifi names the network`() {
        val line = statusLine(CallPhase.NeedsDownloadConsent(40, mobile = false, paused = true), "Otto")
        assertTrue(line, line.contains("on this metered network"))
        assertTrue(line, line.startsWith("Wi-Fi dropped"))
    }

    // T-296: a long name is shortened in the status line, so what the call is doing stays on the screen.
    @Test fun `a long bot name is said by its first word in the status line`() {
        assertEquals("Otto", shortName("Otto"))
        assertEquals("the accountant", shortName("the accountant"))
        assertEquals("Bartholomew", shortName("Bartholomew the Allotment Planner"))
        assertEquals("Ivy-with-a-lo…", shortName("Ivy-with-a-long-synthetic-name"))
    }
}
