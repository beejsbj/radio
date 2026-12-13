package dev.burooj.cockpitradio.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Contract v0's JSON, in and out (docs/contract/v0.md). This is the one place the app knows the
 * contract's event names and field names.
 */
object ContractCodec {
    const val VERSION = "v0"
    private val json = Json { ignoreUnknownKeys = true }

    fun decodeBots(body: String): List<Bot> {
        val root = json.parseToJsonElement(body).jsonObject
        return root.getValue("bots").jsonArray.map { element ->
            val bot = element.jsonObject
            Bot(
                id = bot.string("id")!!,
                name = bot.string("name") ?: bot.string("id")!!,
                description = bot.string("description"),
                color = bot.string("color"),
                faceUrl = bot.string("face_url"),
                isDefault = bot.bool("is_default") ?: false,
            )
        }
    }

    fun decodeReceipt(body: String): SendReceipt {
        val root = json.parseToJsonElement(body).jsonObject
        return SendReceipt(
            botId = root.string("bot")!!,
            clientMessageId = root.string("client_message_id")!!,
            messageId = root.string("message_id")!!,
        )
    }

    /** Message kinds a send can carry. [VOICE_TURN] holds a call turn's transcript. */
    const val TEXT = "text"
    const val VOICE_TURN = "voice_turn"

    fun encodeSend(text: String, clientMessageId: String, kind: String = TEXT): String =
        JsonObject(
            buildMap {
                put("text", JsonPrimitive(text))
                put("client_message_id", JsonPrimitive(clientMessageId))
                if (kind != TEXT) put("kind", JsonPrimitive(kind))
            },
        ).toString()

    /** The error code of an error body, or null. */
    fun errorCode(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.string("code")
    }.getOrNull()

    /** The error message of an error body (meant for a person), or null. */
    fun errorMessage(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.string("message")
    }.getOrNull()

    /** One server-sent event's `data:` envelope as a [ConversationEvent]. */
    fun decodeEvent(data: String): ConversationEvent {
        val envelope = json.parseToJsonElement(data).jsonObject
        val seq = envelope["seq"]?.let { (it as? JsonPrimitive)?.longOrNull } ?: 0L
        val bot = envelope.string("bot") ?: ""
        val type = envelope.string("type") ?: ""
        val d = envelope["data"] as? JsonObject ?: JsonObject(emptyMap())
        return when (type) {
            "message.user" -> ConversationEvent.UserMessage(
                seq, bot, d.string("message_id") ?: "", d.string("client_message_id"), d.string("text") ?: "",
            )
            "turn.started" -> ConversationEvent.TurnStarted(
                seq, bot, d.string("turn_id") ?: "", d.string("client_message_id"),
            )
            "message.delta" -> ConversationEvent.BotText(
                seq, bot, d.string("message_id") ?: "", d.string("turn_id"), d.string("text") ?: "", complete = false,
            )
            "message.completed" -> ConversationEvent.BotText(
                seq, bot, d.string("message_id") ?: "", d.string("turn_id"), d.string("text") ?: "", complete = true,
            )
            "message.deleted" -> ConversationEvent.MessageDeleted(seq, bot, d.string("message_id") ?: "")
            "status" -> ConversationEvent.Working(seq, bot, d.string("state") == "working")
            "turn.completed" -> ConversationEvent.TurnCompleted(
                seq, bot, d.string("turn_id"), d.string("outcome") ?: "success",
            )
            else -> ConversationEvent.Unknown(seq, bot, type)
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
