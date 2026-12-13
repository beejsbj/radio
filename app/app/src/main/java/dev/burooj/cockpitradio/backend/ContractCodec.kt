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
                voice = (bot["voice"] as? JsonObject)
                    ?.mapNotNull { (engine, voice) -> (voice as? JsonPrimitive)?.contentOrNull?.let { engine to it } }
                    ?.toMap()
                    .orEmpty(),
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

    /** The body of `PUT /push`. */
    fun encodePushRegistration(endpoint: String, p256dh: String, auth: String): String =
        JsonObject(mapOf("endpoint" to JsonPrimitive(endpoint), "p256dh" to JsonPrimitive(p256dh), "auth" to JsonPrimitive(auth))).toString()

    /** One `GET /bots/{bot}/history` page. */
    fun decodeHistory(body: String): HistoryPage {
        val root = json.parseToJsonElement(body).jsonObject
        val messages = root.getValue("messages").jsonArray.map { element ->
            val m = element.jsonObject
            HistoryMessage(
                position = (m["position"] as JsonPrimitive).longOrNull!!,
                messageId = m.string("message_id")!!,
                fromBurooj = m.string("role") == "user",
                text = m.string("text") ?: "",
                complete = m.bool("complete") ?: true,
                createdAt = m.string("created_at") ?: "",
            )
        }
        return HistoryPage(
            botId = root.string("bot")!!,
            messages = messages,
            nextBefore = (root["next_before"] as? JsonPrimitive)?.longOrNull,
        )
    }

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
        val at = envelope.string("at") ?: ""
        return when (type) {
            "message.user" -> ConversationEvent.UserMessage(
                seq, bot, d.string("message_id") ?: "", d.string("client_message_id"), d.string("text") ?: "", at,
            )
            "turn.started" -> ConversationEvent.TurnStarted(
                seq, bot, d.string("turn_id") ?: "", d.string("client_message_id"), at,
            )
            "message.delta" -> ConversationEvent.BotText(
                seq, bot, d.string("message_id") ?: "", d.string("turn_id"), d.string("text") ?: "", complete = false, at = at,
            )
            "message.completed" -> ConversationEvent.BotText(
                seq, bot, d.string("message_id") ?: "", d.string("turn_id"), d.string("text") ?: "", complete = true, at = at,
            )
            "message.deleted" -> ConversationEvent.MessageDeleted(seq, bot, d.string("message_id") ?: "", at)
            "status" -> ConversationEvent.Working(seq, bot, d.string("state") == "working", at)
            "turn.completed" -> ConversationEvent.TurnCompleted(
                seq, bot, d.string("turn_id"), d.string("outcome") ?: "success", at,
            )
            else -> ConversationEvent.Unknown(seq, bot, type, at)
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
