package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.BotChatCodec
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.Sender
import dev.burooj.cockpitradio.botchat.BotChatLine
import dev.burooj.cockpitradio.botchat.BotChatState

/** Otto's Bot Chat from the plugin's fixture (contract/fixtures/v0/bot-chat-history.json), plus two sends on their way. */
object BotChatFixture {
    val otto = Bot("otto", "Otto", null, null, null, isDefault = true, botChat = true)

    fun state(): BotChatState {
        val page = BotChatCodec.decodePage(Fixtures.read("bot-chat-history.json"))
        val stored = page.messages.map { BotChatLine(it.messageId, it.sender, it.text, it.createdAt) }
        return BotChatState(
            lines = stored + listOf(
                BotChatLine("c_map", Sender.Burooj, "Ask Librarian about the map.", "", BotChatLine.Delivery.Sending),
                BotChatLine("c_bad", Sender.Burooj, "And the globe?", "",
                    BotChatLine.Delivery.NotSent("Hermes Agent refused this message (invalid_params).")),
                BotChatLine("c_fwd", Sender.Burooj, "And the compass?", "", BotChatLine.Delivery.Forwarded),
            ),
            working = true,
            loading = false,
            connected = true,
        )
    }

    private val librarian = Sender(Sender.Kind.BOT, "librarian", "Librarian")
    private val klaw = Sender(Sender.Kind.BOT, "klaw", "Klaw")
    private val ottoSays = Sender(Sender.Kind.BOT, "otto", "Otto")

    /**
     * Bots taking turns (T-290 round 2): Otto speaks right after the Librarian and after Klaw, and Klaw speaks twice in a row,
     * so a header is needed for who is speaking, and not repeated for one bot's second line. Synthetic.
     */
    fun turns() = BotChatState(
        lines = listOf(
            BotChatLine("t1", Sender.Burooj, "Who has the atlas?", "2025-12-13T00:00:00.000Z"),
            BotChatLine("t2", librarian, "I do. It is due Friday.", "2025-12-13T00:00:05.000Z"),
            BotChatLine("t3", ottoSays, "Then I will remind you on Thursday.", "2025-12-13T00:00:10.000Z"),
            BotChatLine("t4", klaw, "Noted.", "2025-12-13T00:00:15.000Z"),
            BotChatLine("t5", klaw, "Also: the **globe** is in the map room.", "2025-12-13T00:00:16.000Z"),
            BotChatLine("t6", ottoSays, "Thanks, both.", "2025-12-13T00:00:20.000Z"),
        ),
        loading = false,
        connected = true,
    )
}
