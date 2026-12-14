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
    // Burooj approves on the text the card shows, so it must mean exactly what runs (review of #64, round 2).
    private fun same(command: String, home: String? = null) = assertEquals(command, CardText.cleanCommand(command, home))

    @Test fun `only an exactly single-quoted bash -c or sh -c wrapper with nothing after it is dropped`() {
        assertEquals("ls -la /srv/projects", CardText.cleanCommand("bash -c 'ls -la /srv/projects'"))
        assertEquals("cd /tmp && rm -rf *", CardText.cleanCommand("sh -c 'cd /tmp && rm -rf *'"))
        assertEquals("make", CardText.cleanCommand("/bin/bash -c 'make'"))
        same("rm -r /tmp/cockpit-t222")
    }

    @Test fun `an unquoted -c body stays as written, because only its first word is the command`() {
        // Run as written, cd gets /tmp as $0 and rm -rf * runs where the shell started.
        same("bash -c cd /tmp && rm -rf *")
    }

    @Test fun `a login shell, another shell or a double-quoted body stays as written`() {
        same("bash -lc 'make'")
        same("zsh -c 'make'")
        same("""bash -c "rm -rf ${'$'}DIR"""")
    }

    @Test fun `an env prefix, a chain after the wrapper or a quote inside it keeps the command as written`() {
        same("FOO=1 bash -c 'make'")
        same("bash -c 'cd /tmp' && rm -rf *")
        same("bash -c 'cd /tmp'; rm -rf *")
        same("""bash -c 'echo '\''x'\'''""")
        same("bash -c 'echo 'x''")
        same("bash -c 'make' x")
    }

    @Test fun `no home folder becomes a tilde unless it is the bot's own, as a whole path`() {
        // The app doesn't know the bot's home today, so nothing changes.
        same("cat /root/.ssh/id_rsa")
        same("ls /home/example/x")
        val home = "/home/example"
        assertEquals("ls ~/x", CardText.cleanCommand("ls /home/example/x", home))
        assertEquals("cd ~ && make", CardText.cleanCommand("cd /home/example && make", home))
        same("cat /root/.ssh/id_rsa", home)
        same("rm -rf /home/example.bak", home)
        same("ls /home/other/x", home)
        same("cp a/home/example/x b", home)
        // A tilde in quotes isn't expanded, so a quoted path stays.
        same("echo '/home/example/x'", home)
        same("""echo "/home/example/x"""", home)
        same("""echo "a\" /home/example/x"""", home)
    }

    @Test fun `the approval body drops what the card already shows`() {
        val body = CardText.approvalBody(ConversationFixture.approvalText, "rm -r /tmp/cockpit-t222")
        assertEquals("Why it was flagged: recursive delete\n\nIf you don't answer within 5 minutes it will NOT run.", body)
        // A different block stays.
        assertEquals("```\nls\n```", CardText.approvalBody("```\nls\n```", "rm x"))
    }

    @Test fun `with no command the first line stays, since it is all there is`() {
        assertEquals("Otto needs your OK to restart nginx.", CardText.approvalBody("Otto needs your OK to restart nginx.", null))
        // A missing command reaches the store as "" (the Opus re-check of #3): that's no command too.
        assertEquals("Otto needs your OK to restart nginx.", CardText.approvalBody("Otto needs your OK to restart nginx.", ""))
    }

    @Test fun `every invisible character in a command is shown as its code`() {
        assertEquals("echo ok⟨U+202E⟩txt.sh", CardText.visible("echo ok‮txt.sh")) // a right-to-left override
        assertEquals("rm -rf /tmp/x⟨U+000D⟩", CardText.visible("rm -rf /tmp/x\r"))
        assertEquals("a⟨U+200B⟩b⟨U+2066⟩c⟨U+0007⟩", CardText.visible("a​b⁦c\u0007"))
        assertEquals("x⟨U+2028⟩y", CardText.visible("x y"))
        assertEquals("⟨U+E0041⟩", CardText.visible(String(Character.toChars(0xE0041)))) // a tag character
        // What a reader sees anyway stays as it is: new lines, tabs and ordinary text.
        assertEquals("cd /tmp &&\n\tmake «all»", CardText.visible("cd /tmp &&\n\tmake «all»"))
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
