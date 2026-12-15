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

    @Test
    fun `a choice can be named by its number`() {
        val shifts = listOf("Afternoon 12-5", "Evening 5-9", "Full day")
        assertEquals("Evening 5-9", SpokenApprovals.choiceIn("option 2", shifts))
        assertEquals("Full day", SpokenApprovals.choiceIn("option three", shifts))
        assertEquals("Afternoon 12-5", SpokenApprovals.choiceIn("number one please", shifts))
        assertEquals(null, SpokenApprovals.choiceIn("option 4", shifts))
    }

    @Test
    fun `an answer that rules a choice out names none, so it is asked again`() {
        val shifts = listOf("Afternoon 12-5", "Evening 5-9", "Full day")
        assertEquals(null, SpokenApprovals.choiceIn("not the evening", shifts))
        assertEquals(null, SpokenApprovals.choiceIn("anything except the evening", shifts))
        assertEquals(null, SpokenApprovals.choiceIn("not work", listOf("Home", "Work")))
        assertEquals(null, SpokenApprovals.choiceIn("no, not home", listOf("Home", "Work")))
        assertEquals("No", SpokenApprovals.choiceIn("no", listOf("Yes", "No"))) // unless the negation is the choice
    }

    @Test
    fun `a command with shell symbols is never read out, so a garbled reading can't be approved`() {
        // Provisional (T-218, option b): only letters, digits, spaces and / . _ - : = , @ + ' " are read; a pipe, a
        // redirect, a chain, a variable or a substitution can't be heard reliably, so the approval stays on the phone.
        for (command in listOf("ls | rm -r /tmp/x", "cd /tmp; rm -r x", "echo hi > /etc/hosts", "sort < list",
            "mkdir -p /tmp/a && rm -r /tmp/a", "rm -r \$HOME/x", "echo `id`", "rm -r /tmp/*", "rm -r ~/x", "a & b")) {
            assertEquals(command, "", SpokenApprovals.approvalWords(command, "recursive delete"))
        }
        assertEquals("run rm -r /tmp/cockpit-t218", SpokenApprovals.approvalWords("rm -r /tmp/cockpit-t218", ""))
    }

    @Test
    fun `a command with a look-alike letter is never read out, so a path heard is the path that runs`() {
        // Opus, #35 round 3: a Cyrillic "х" or a full-width "ｘ" sounds like "x" but names another path. Only ASCII is read.
        for (command in listOf("rm -r /tmp/\u0445", "rm -r /tmp/\uFF58", "rm -r /tmp/caf\u00e9")) {
            assertEquals(command, "", SpokenApprovals.approvalWords(command, "recursive delete"))
        }
    }

    // T-345 item 8 (Codex on #35): "option two or option three" names two choices, so it names none.
    @Test
    fun `two choices named by number name none, so the card is asked again`() {
        val shifts = listOf("Afternoon 12-5", "Evening 5-9", "Full day")
        assertEquals(null, SpokenApprovals.choiceIn("option two or option three", shifts))
        // No negation in it ("no wait" would name none by the negation rule alone): only the number rule decides.
        assertEquals(null, SpokenApprovals.choiceIn("number 1, actually number 3", shifts))
        assertEquals("the same number twice is one choice", "Evening 5-9", SpokenApprovals.choiceIn("option two, yes option two", shifts))
    }
}
