package dev.burooj.cockpitradio.backend

import dev.burooj.cockpitradio.update.AppBuild
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
                botChat = bot.bool("bot_chat") ?: false,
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

    /**
     * Message kinds a send can carry. [VOICE_TURN] holds a call turn's transcript, [VOICE_MESSAGE] (T-224) a
     * message Burooj recorded outside a call: a transcript too, never audio. [VOICE_REPLY] is a bot's message
     * that answers a voice message.
     */
    const val TEXT = "text"
    const val VOICE_TURN = "voice_turn"
    const val VOICE_MESSAGE = "voice_message"
    const val VOICE_REPLY = "voice_reply"

    fun encodeSend(text: String, clientMessageId: String, kind: String = TEXT): String =
        JsonObject(
            buildMap {
                put("text", JsonPrimitive(text))
                put("client_message_id", JsonPrimitive(clientMessageId))
                if (kind != TEXT) put("kind", JsonPrimitive(kind))
            },
        ).toString()

    /** The reply to stopping a turn (`POST /bots/{bot}/turns/{turn}/stop`, T-301): its `result`. */
    fun decodeTurnStop(body: String): TurnStop =
        when (val result = json.parseToJsonElement(body).jsonObject.string("result")) {
            "stopping" -> TurnStop.Stopping
            "already_finished" -> TurnStop.AlreadyFinished
            else -> throw IllegalArgumentException("the answer to a stop names no known result: $result")
        }

    /** The body answering an approval card (`POST /bots/{bot}/approvals/{id}`). */
    fun encodeApprovalAnswer(choice: String): String = JsonObject(mapOf("choice" to JsonPrimitive(choice))).toString()

    /** The body answering a question card (`POST /bots/{bot}/questions/{id}`). */
    fun encodeQuestionAnswer(answer: String): String = JsonObject(mapOf("answer" to JsonPrimitive(answer))).toString()

    /** The body answering a multi-select question card with several of its choices. */
    fun encodeQuestionAnswers(answers: List<String>): String =
        JsonObject(mapOf("answers" to JsonArray(answers.map { JsonPrimitive(it) }))).toString()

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
                // T-232 adds it; a page from before then has none, and its messages are plain text.
                kind = m.string("kind") ?: TEXT,
                attachments = decodeAttachments(m["attachments"]),
            )
        }
        return HistoryPage(
            botId = root.string("bot")!!,
            messages = messages,
            nextBefore = (root["next_before"] as? JsonPrimitive)?.longOrNull,
            // T-229 adds it; a backend that names no log is taken to have one log.
            logId = root.string("log_id"),
        )
    }

    /** The `attachments` of a message (T-223): empty when the field is missing or a part of it is unreadable. */
    fun decodeAttachments(element: JsonElement?): List<AttachmentInfo> =
        (element as? JsonArray).orEmpty().mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            AttachmentInfo(
                id = o.string("id") ?: return@mapNotNull null,
                name = o.string("name") ?: "attachment",
                type = o.string("type") ?: "application/octet-stream",
                size = (o["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
            )
        }

    /** The receipt of a send, with the attachments the backend kept (T-223). */
    fun decodeReceiptAttachments(body: String): List<AttachmentInfo> =
        decodeAttachments(json.parseToJsonElement(body).jsonObject["attachments"])

    /** `GET /app/latest` (T-235). */
    fun decodeBuild(body: String): AppBuild {
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw BackendException.BadAnswer(e)
        }
        fun missing(name: String): Nothing =
            throw BackendException.BadAnswer(IllegalArgumentException("the build is missing \"$name\""))
        fun number(name: String): Long = (root[name] as? JsonPrimitive)?.longOrNull ?: missing(name)
        return AppBuild(
            versionCode = number("version_code"),
            versionName = root.string("version_name") ?: missing("version_name"),
            sha = root.string("sha") ?: missing("sha"),
            sha256 = (root.string("sha256") ?: missing("sha256")).lowercase(),
            size = number("size"),
            summary = root.string("summary") ?: "",
        )
    }

    /** `POST /judge/addressed` (T-215). */
    fun encodeJudgeAddressed(transcript: String, currentBotId: String): String =
        JsonObject(mapOf("transcript" to JsonPrimitive(transcript), "current_bot" to JsonPrimitive(currentBotId))).toString()

    fun decodeJudgeAddressed(body: String): Addressing {
        val root = json.parseToJsonElement(body).jsonObject
        val provider = root.string("provider") ?: throw IllegalArgumentException("the judge's answer names no provider")
        return Addressing(
            toABot = (root["addressed_to_bot"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: throw IllegalArgumentException("the judge's answer needs a Boolean addressed_to_bot"),
            botId = root.string("bot"),
            confidence = (root["confidence"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull(),
            provider = provider,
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
    fun decodeEvent(data: String, eventName: String? = null): ConversationEvent {
        val envelope = json.parseToJsonElement(data).jsonObject
        fun number(value: JsonElement?) = (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        val seq = number(envelope["seq"]) ?: 0L
        val bot = envelope.string("bot") ?: ""
        val type = (envelope["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        // Missing SSE names are allowed. When both labels exist they must agree
        // on evidence, especially a withdrawal disguised as an unrelated event.
        if (!eventName.isNullOrEmpty() && eventName != type &&
            (SseParser.isEvidence(eventName) || SseParser.isEvidence(type))) {
            return ConversationEvent.Unknown(seq, bot, "unreadable", at = envelope.string("at") ?: "")
        }
        val d = envelope["data"] as? JsonObject ?: JsonObject(emptyMap())
        val at = envelope.string("at") ?: ""
        // A JSON number or Boolean cannot identify a run, even when its printed
        // form matches a real string ID. Unbound messages may omit it or use null.
        // Keep independent events such as withdrawal keyed by their own message ID.
        fun id(key: String) = (d[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        val turnId = id("turn_id")
        // A missing client can be recovered from a start. A damaged one cannot.
        if ((type == "turn.started" || type == "turn.completed") &&
            "client_message_id" in d && id("client_message_id") == null) {
            return ConversationEvent.Unknown(seq, bot, "unreadable", at)
        }
        if (type == "message.completed" && turnId == null && d["turn_id"]?.let { it !is JsonNull } == true) {
            return ConversationEvent.Unknown(seq, bot, type, at)
        }
        return when (type) {
            "message.user" -> ConversationEvent.UserMessage(
                seq, bot, d.string("message_id") ?: "", d.string("client_message_id"), d.string("text") ?: "", at,
                kind = d.string("kind") ?: TEXT,
                attachments = decodeAttachments(d["attachments"]),
            )
            "turn.started" -> ConversationEvent.TurnStarted(
                seq, bot, turnId ?: "", id("client_message_id"), at,
            )
            "message.delta", "message.completed" -> {
                // A malformed update must not replace an earlier answer in the call or chat.
                val text = (d["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return ConversationEvent.Unknown(seq, bot, type, at)
                ConversationEvent.BotText(
                    seq, bot, id("message_id") ?: return ConversationEvent.Unknown(seq, bot, type, at),
                    turnId, text, complete = type == "message.completed", at = at,
                    kind = d.string("kind") ?: TEXT,
                )
            }
            "message.deleted" -> ConversationEvent.MessageDeleted(
                seq, bot, id("message_id") ?: return ConversationEvent.Unknown(seq, bot, type, at), at,
            )
            "status" -> ConversationEvent.Working(seq, bot, d.string("state") == "working", at)
            "turn.completed" -> ConversationEvent.TurnCompleted(
                seq, bot, turnId, when {
                    d["outcome_confirmed"] == JsonPrimitive(true) -> d.string("outcome") ?: "unknown"
                    // Older v0 plugins also use success to close a reply before the run's hook.
                    d.string("outcome") == "success" -> "provisional"
                    else -> "unknown"
                }, at, id("client_message_id"),
                verifiedResultSeq = number(d["verified_result_seq"])?.takeIf { it > 0 && it < seq },
            )
            "tool.started" -> ConversationEvent.ToolStarted(
                seq, bot, d.string("tool_id") ?: "", turnId, d.string("label") ?: "", at,
            )
            "tool.completed" -> ConversationEvent.ToolCompleted(seq, bot, d.string("tool_id") ?: "", turnId, at)
            "approval.requested" -> ConversationEvent.ApprovalRequested(
                seq, bot, d.string("approval_id") ?: "", turnId, d.string("text") ?: "",
                d.string("command") ?: "", d.string("description") ?: "",
                (d["choices"] as? JsonArray).orEmpty().mapNotNull { c ->
                    val o = c as? JsonObject ?: return@mapNotNull null
                    val choice = o.string("choice") ?: return@mapNotNull null
                    CardChoice(choice, o.string("label") ?: choice, o.string("style") ?: "")
                },
                at, id("client_message_id"),
            )
            "approval.resolved" -> ConversationEvent.ApprovalResolved(
                seq, bot, d.string("approval_id") ?: "", d.string("choice"), d.string("outcome") ?: "answered", at,
            )
            "question.asked" -> ConversationEvent.QuestionAsked(
                seq, bot, d.string("question_id") ?: "", turnId, d.string("text") ?: "",
                (d["choices"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                d.bool("multi_select") ?: false, at, id("client_message_id"),
            )
            "question.answered" -> ConversationEvent.QuestionAnswered(
                seq, bot, d.string("question_id") ?: "", d.string("answer"), d.string("outcome") ?: "answered", at,
                answers = (d["answers"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            )
            else -> ConversationEvent.Unknown(seq, bot, type, at)
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
