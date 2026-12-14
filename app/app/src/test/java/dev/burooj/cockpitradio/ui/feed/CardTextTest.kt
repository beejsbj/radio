package dev.burooj.cockpitradio.ui.feed

import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.ui.ConversationFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** T-269 wave 2: an approval shows its command plainly, and a settled card shrinks to one line. */
class CardTextTest {
    @Test fun `a command loses its shell wrapper and shows the home folder as a tilde`() {
        assertEquals("ls -la ~/projects", CardText.cleanCommand("bash -lc 'ls -la /home/admin/projects'"))
        assertEquals("cd ~ && make", CardText.cleanCommand("/bin/sh -c \"cd /Users/burooj && make\""))
        assertEquals("rm -r /tmp/cockpit-t222", CardText.cleanCommand("rm -r /tmp/cockpit-t222"))
        assertEquals("cat ~/.bashrc", CardText.cleanCommand("cat /root/.bashrc"))
        // A quote inside the quoted command: not read for certain, so left as written (only the home folder changes).
        assertEquals("bash -c 'echo 'x''", CardText.cleanCommand("bash -c 'echo 'x''"))
        assertEquals("/homework/a", CardText.cleanCommand("/homework/a"))
    }

    @Test fun `the approval body drops what the card already shows`() {
        val body = CardText.approvalBody(ConversationFixture.approvalText, "rm -r /tmp/cockpit-t222")
        assertEquals("Why it was flagged: recursive delete\n\nIf you don't answer within 5 minutes it will NOT run.", body)
        // A different block stays.
        assertEquals("```\nls\n```", CardText.approvalBody("```\nls\n```", "rm x"))
    }

    private val choices = ConversationFixture.approvalChoices

    @Test fun `a settled approval shrinks to its receipt`() {
        assertNull(CardText.approvalReceipt(Card(choices), labelOf = { it }))
        assertNull(CardText.approvalReceipt(Card(choices, CardState.Refused, "once"), labelOf = { it }))
        assertEquals("Allowed once", CardText.approvalReceipt(Card(choices, CardState.Answered, "once"), labelOf = { it }))
        assertEquals("Denied", CardText.approvalReceipt(Card(choices, CardState.Answered, "deny"), labelOf = { it }))
        assertEquals("Answered elsewhere", CardText.approvalReceipt(Card(choices, CardState.Answered, null), labelOf = { it }))
        assertEquals("Closed without an answer", CardText.approvalReceipt(Card(choices, CardState.Closed), labelOf = { it }))
    }

    @Test fun `a settled question shrinks to its answer`() {
        val regions = listOf("eu-west", "us-east").map { CardChoice(it, it) }
        assertEquals("Answered “eu-west”", CardText.questionReceipt(Card(regions, CardState.Answered, "eu-west")))
        assertEquals("Answered “eu-west, us-east”",
            CardText.questionReceipt(Card(regions, CardState.Answered, "eu-west, us-east", multiSelect = true, answers = listOf("eu-west", "us-east"))))
        assertNull(CardText.questionReceipt(Card(regions, CardState.Sending, "eu-west")))
    }
}
