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
}
