package dev.burooj.cockpitradio.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-268: the app reads the plugin's Bot Chat fixtures (contract/fixtures/v0, scripted by test_botchat.py). */
class BotChatCodecTest {
    @Test fun `the bot list says which bots have a Bot Chat, and an old list says none`() {
        val bots = ContractCodec.decodeBots(Fixtures.read("bot-chat-bots.json"))
        assertEquals(mapOf("librarian" to true, "otto" to true, "rose" to false), bots.associate { it.id to it.botChat })
        // A backend from before T-268 sends no field: no Bot Chat.
        assertTrue(ContractCodec.decodeBots("""{"bots":[{"id":"otto","name":"Otto"}]}""").none { it.botChat })
    }

    @Test fun `a history page labels each message with who wrote it`() {
        val page = BotChatCodec.decodePage(Fixtures.read("bot-chat-history.json"))
        assertEquals("otto", page.botId)
        assertEquals("botchat-sess_root_0001", page.logId)
        assertEquals(
            listOf(
                Triple(Sender.Kind.BUROOJ, null, "Burooj"),
                Triple(Sender.Kind.BOT, "otto", "Otto"),
                Triple(Sender.Kind.BOT, "librarian", "Librarian"),
                Triple(Sender.Kind.NOTICE, null, "Hermes Agent"),
                Triple(Sender.Kind.BUROOJ, null, "Burooj"),
                Triple(Sender.Kind.BOT, "otto", "Otto"),
            ),
            page.messages.map { Triple(it.sender.kind, it.sender.botId, it.sender.name) },
        )
        val sent = page.messages.single { it.clientMessageId != null }
        assertEquals("c_ask" to "c_ask", sent.messageId to sent.clientMessageId)
        assertEquals(listOf(101L, 102L, 103L, 105L, 107L, 108L), page.messages.map { it.position })
    }

    @Test fun `the stream carries each message whole, with its sender and its Bot Chat`() {
        val parser = SseParser()
        val events = Fixtures.read("stream-bot-chat.sse").lines().mapNotNull { parser.feed(it) }.map { BotChatCodec.decodeEvent(it.data) }
        assertEquals(7, events.size)
        assertEquals(BotChatEvent.Working(1, true), events.first())
        assertEquals(BotChatEvent.Working(7, false), events.last())
        val messages = events.filterIsInstance<BotChatEvent.Message>()
        assertEquals(
            listOf(
                Triple(Sender.Kind.BUROOJ, "Burooj", true),
                Triple(Sender.Kind.BOT, "Librarian", false),
                Triple(Sender.Kind.BOT, "Librarian", true),
                Triple(Sender.Kind.BOT, "Otto", false),
                Triple(Sender.Kind.BOT, "Otto", true),
            ),
            messages.map { Triple(it.message.sender.kind, it.message.sender.name, it.complete) },
        )
        assertTrue(messages.all { it.logId == "botchat-sess_root_0001" })
        assertEquals("The map is in the annex.", messages[2].message.text)
    }

    @Test fun `a stream told to resync says so`() {
        // As the backend writes it (plugin/cockpit/server.py): no id, so nothing resumes from it.
        assertEquals(BotChatEvent.Resync(42), BotChatCodec.decodeEvent("""{"v":0,"seq":42,"type":"stream.resync","bot":"otto","at":"2026-12-13T00:00:00.000Z","data":{},"conversation":"bot-chat"}"""))
    }

    @Test fun `a message without a sender is the bot's own, or Burooj's when it is his`() {
        assertEquals(Sender(Sender.Kind.BOT, "otto", "otto"), BotChatCodec.sender(null, fromBurooj = false, botId = "otto"))
        assertEquals(Sender.Burooj, BotChatCodec.sender(null, fromBurooj = true, botId = "otto"))
    }
}
