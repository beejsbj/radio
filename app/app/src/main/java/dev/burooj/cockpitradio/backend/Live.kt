package dev.burooj.cockpitradio.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Live mode's part of the contract (T-225; docs/contract/v0.md, "Live mode"). The phone never holds the live
 * voice's provider key: it asks the backend for a [LiveCredential] good for one session of a few minutes.
 */
data class LiveCredential(
    /** The short-lived secret that opens one live session at [url]. A secret while it lasts: never logged. */
    val credential: String,
    val expiresAt: String,
    val url: String,
    val model: String,
    /** What the live voice is called: one backend setting, "Radio" by default (the live voice is the app). */
    val personaName: String,
    val readTools: Set<String> = emptySet(),
)

/** Why there is no live voice for this call. Each means: carry on in direct mode. */
enum class LiveUnavailableReason { Off, Credit, Quota, Key, Network }

class LiveUnavailable(val reason: LiveUnavailableReason) : Exception("Live mode is unavailable (${reason.name.lowercase()}).")

/** One line of a live exchange, as Radio's transcript route takes it. */
data class LiveLine(val speaker: LiveSpeaker, val text: String)

enum class LiveSpeaker(val wire: String) { Burooj("burooj"), LiveVoice("live_voice") }

object LiveCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun decodeCredential(body: String): LiveCredential {
        val o = json.parseToJsonElement(body).jsonObject
        fun text(name: String) = (o[name] as? JsonPrimitive)?.contentOrNull ?: error("no $name")
        return LiveCredential(
            credential = text("credential"),
            expiresAt = text("expires_at"),
            url = text("url"),
            model = text("model"),
            readTools = (o["read_tools"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty(),
            personaName = (o["persona"]?.jsonObject?.get("name") as? JsonPrimitive)?.contentOrNull ?: error("no persona"),
        )
    }

    /** Why a credential was refused, from the error body: `live_off`, or `live_refused` and its reason. */
    fun refusal(body: String): LiveUnavailableReason? = runCatching {
        val error = json.parseToJsonElement(body).jsonObject["error"]?.jsonObject ?: return null
        when ((error["code"] as? JsonPrimitive)?.contentOrNull) {
            "live_off" -> LiveUnavailableReason.Off
            "live_refused" -> when ((error["reason"] as? JsonPrimitive)?.contentOrNull) {
                "credit" -> LiveUnavailableReason.Credit
                "quota" -> LiveUnavailableReason.Quota
                "key" -> LiveUnavailableReason.Key
                else -> LiveUnavailableReason.Network
            }
            else -> null
        }
    }.getOrNull()

    /** `GET /bots/{bot}/summary`: the summary text, empty when the bot's memory is. */
    fun decodeSummary(body: String): String =
        (json.parseToJsonElement(body).jsonObject["summary"] as? JsonPrimitive)?.contentOrNull ?: error("no summary")

    /**
     * What the live voice is told, silently, when the call moves to [botName] (T-226): who the call is with now,
     * and what that bot knows. Its prompt carried only the first bot's summary.
     */
    fun switchedTo(botName: String, summary: String?): String = buildString {
        append("The call is now with $botName. Asks and changes go to $botName from here on.")
        if (!summary.isNullOrBlank()) append("\n\nWhat $botName knows:\n${summary.trim()}")
    }

    fun encodeCredentialRequest(botId: String): String = buildJsonObject { put("bot", botId) }.toString()

    /** Invalid arguments must fail before a request can select the default date or home location. */
    fun encodeToolCall(arguments: String): String = buildJsonObject {
        put("arguments", json.parseToJsonElement(arguments).jsonObject)
    }.toString()

    fun encodeTranscript(exchangeId: String, lines: List<LiveLine>): String = buildJsonObject {
        put("client_message_id", exchangeId)
        put("lines", buildJsonArray {
            lines.forEach { line -> add(buildJsonObject { put("speaker", line.speaker.wire); put("text", line.text) }) }
        })
    }.toString()

    internal fun confirmsAppend(body: String, exchangeId: String, count: Int): Boolean {
        val receipt = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return false
        return receipt["appended"] == JsonPrimitive(true) && receipt["conversation"] == JsonPrimitive("radio") &&
            receipt["client_message_id"] == JsonPrimitive(exchangeId) && receipt["lines"] == JsonPrimitive(count) &&
            (receipt["duplicate"] == JsonPrimitive(true) || receipt["duplicate"] == JsonPrimitive(false))
    }
}
