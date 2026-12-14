package dev.burooj.cockpitradio.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/*
 * A bot's Bot Chat (T-268, ADR 0006, contract v0 "Bot Chat"): its Hermes Agent session titled "Bot Chat",
 * the one where the bot can message other bots. Radio shows it as one more conversation per bot. Its
 * messages come from the session itself, so unlike the Radio conversation they are not kept on the phone:
 * only Burooj's own sends wait in their outbox until the backend takes them.
 */

/** Who wrote a Bot Chat message: Burooj, a bot (this one or another, by [name]), or a Hermes Agent notice. */
data class Sender(val kind: Kind, val botId: String?, val name: String) {
    enum class Kind { BUROOJ, BOT, NOTICE }

    companion object {
        val Burooj = Sender(Kind.BUROOJ, null, "Burooj")
    }
}

data class BotChatMessage(
    val messageId: String,
    /** Set on a message Radio sent: the id the phone queued it under (and its [messageId]). */
    val clientMessageId: String?,
    val sender: Sender,
    val text: String,
    /** The session's row id: only grows. Null for an echo of Burooj's send that came before its row. */
    val position: Long?,
    val createdAt: String,
) {
    val fromBurooj: Boolean get() = sender.kind == Sender.Kind.BUROOJ
}

/** One history page. [logId] names the Bot Chat: a new one means Hermes Agent replaced it. */
data class BotChatPage(val botId: String, val logId: String?, val messages: List<BotChatMessage>, val nextBefore: Long?)

/** One event on a Bot Chat's stream. */
sealed interface BotChatEvent {
    val seq: Long

    /** Not a contract event: the backend took the stream (as [ConversationEvent.StreamOpened]). */
    data class Opened(override val seq: Long, val epoch: String?, val restarted: Boolean) : BotChatEvent

    /** A message, whole when [complete]; [logId] is the Bot Chat it belongs to. */
    data class Message(override val seq: Long, val message: BotChatMessage, val logId: String?, val complete: Boolean) : BotChatEvent

    data class Working(override val seq: Long, val working: Boolean) : BotChatEvent

    /** Anything else; ignored, as the contract asks, but its seq still counts. */
    data class Other(override val seq: Long) : BotChatEvent

    /**
     * `stream.resync`, the stream's last event: it can no longer be served in order (it fell a whole buffer
     * behind, or resumed from a seq the backend let go of). Reconnect without `after` and read history afresh.
     */
    data class Resync(override val seq: Long) : BotChatEvent
}

/** Contract v0's Bot Chat JSON. */
object BotChatCodec {
    private val json = Json { ignoreUnknownKeys = true }

    /** `GET /bots/{bot}/bot-chat/history`. */
    fun decodePage(body: String): BotChatPage {
        val root = json.parseToJsonElement(body).jsonObject
        val botId = root.string("bot")!!
        return BotChatPage(
            botId = botId,
            logId = root.string("log_id"),
            messages = root.getValue("messages").jsonArray.map { element ->
                val m = element.jsonObject
                message(m, botId, fromBurooj = m.string("role") == "user", position = (m["position"] as? JsonPrimitive)?.longOrNull)
            },
            nextBefore = (root["next_before"] as? JsonPrimitive)?.longOrNull,
        )
    }

    /** One `data:` envelope from `GET /bots/{bot}/bot-chat/events`. */
    fun decodeEvent(data: String): BotChatEvent {
        val envelope = json.parseToJsonElement(data).jsonObject
        val seq = (envelope["seq"] as? JsonPrimitive)?.longOrNull ?: 0L
        val botId = envelope.string("bot") ?: ""
        val d = envelope["data"] as? JsonObject ?: JsonObject(emptyMap())
        val position = (d["position"] as? JsonPrimitive)?.longOrNull
        return when (envelope.string("type")) {
            "message.user" -> BotChatEvent.Message(seq, message(d, botId, fromBurooj = true, position), d.string("log_id"), complete = true)
            "message.delta" -> BotChatEvent.Message(seq, message(d, botId, fromBurooj = false, position), d.string("log_id"), complete = false)
            "message.completed" -> BotChatEvent.Message(seq, message(d, botId, fromBurooj = false, position), d.string("log_id"), complete = true)
            "status" -> BotChatEvent.Working(seq, d.string("state") == "working")
            "stream.resync" -> BotChatEvent.Resync(seq)
            else -> BotChatEvent.Other(seq)
        }
    }

    private fun message(m: JsonObject, botId: String, fromBurooj: Boolean, position: Long?) = BotChatMessage(
        messageId = m.string("message_id")!!,
        clientMessageId = m.string("client_message_id"),
        sender = sender(m["sender"], fromBurooj, botId),
        text = m.string("text") ?: "",
        position = position,
        createdAt = m.string("created_at") ?: "",
    )

    /** The contract's `sender`; a message without one is Burooj's (role user) or the bot's own. */
    fun sender(element: JsonElement?, fromBurooj: Boolean, botId: String): Sender {
        val o = element as? JsonObject
        val kind = when (o?.string("kind")) {
            "burooj" -> Sender.Kind.BUROOJ
            "bot" -> Sender.Kind.BOT
            "notice" -> Sender.Kind.NOTICE
            else -> if (fromBurooj) Sender.Kind.BUROOJ else Sender.Kind.BOT
        }
        return when (kind) {
            Sender.Kind.BUROOJ -> Sender.Burooj
            Sender.Kind.BOT -> Sender(kind, o?.string("id") ?: if (o == null) botId else null, o?.string("name") ?: botId)
            Sender.Kind.NOTICE -> Sender(kind, null, o?.string("name") ?: "Hermes Agent")
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull
}
