package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** T-218: what is read out for an approval, and which choice a spoken answer names. */
class SpokenApprovalsWordsTest {
    @Test
    fun `a command is read out whole, with why it was flagged`() {
        assertEquals("run rm -r /tmp/cockpit-t222, flagged as recursive delete",
            SpokenApprovals.approvalWords("rm -r /tmp/cockpit-t222", "recursive delete"))
        assertEquals("run touch /tmp/x", SpokenApprovals.approvalWords("touch /tmp/x", ""))
    }

    @Test
    fun `a command that can't be read out whole gives no words, so it stays on the phone`() {
        assertEquals("", SpokenApprovals.approvalWords("", "recursive delete"))
        assertEquals("", SpokenApprovals.approvalWords("cd /tmp\nrm -r x", "recursive delete"))
        assertEquals("", SpokenApprovals.approvalWords("echo " + "a".repeat(200), "long"))
    }

    @Test
    fun `a spoken answer names the one choice it matches, or none`() {
        val shifts = listOf("Afternoon 12-5", "Evening 5-9", "Full day")
        assertEquals("Evening 5-9", SpokenApprovals.choiceIn("the evening one", shifts))
        assertEquals("Evening 5-9", SpokenApprovals.choiceIn("five to nine", shifts))
        assertEquals("Full day", SpokenApprovals.choiceIn("full day please", shifts))
        assertEquals("Afternoon 12-5", SpokenApprovals.choiceIn("the first one", shifts))
        assertEquals("Full day", SpokenApprovals.choiceIn("the last one", shifts))
        assertEquals(null, SpokenApprovals.choiceIn("the blue one", shifts))
        assertEquals(null, SpokenApprovals.choiceIn("afternoon or evening", shifts))
        assertEquals(null, SpokenApprovals.choiceIn("five", shifts)) // in two choices
        assertEquals("Work", SpokenApprovals.choiceIn("work", listOf("Home", "Work")))
    }
}
