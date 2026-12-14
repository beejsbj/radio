package dev.burooj.cockpitradio.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * What the plugin publishes to a device's ntfy topic (docs/contract/v0.md, "Pushes"): a finished
 * reply from a bot. The body carries data, and Radio draws the notification itself.
 */
data class PushPayload(
    val botId: String,
    val messageId: String,
    val text: String,
    val at: String?,
    /** The reply was too long for a push: [text] is its start, and the rest is fetched from the backend's history. */
    val truncated: Boolean = false,
    /** The reply answers a voice message (T-224): it is meant to be heard, not only read. */
    val voice: Boolean = false,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** The reply [bytes] describe, or null when they are not a v0 reply push (the app ignores kinds it doesn't know). */
        fun parse(bytes: ByteArray): PushPayload? = try {
            val root = json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
            fun string(key: String) = (root[key] as? JsonPrimitive)?.contentOrNull
            if (string("kind") != "reply") {
                null
            } else {
                val text = string("text")?.takeIf { it.isNotBlank() }
                val bot = string("bot")?.takeIf { it.isNotEmpty() }
                val id = string("message_id")?.takeIf { it.isNotEmpty() }
                if (text == null || bot == null || id == null) null else PushPayload(bot, id, text, string("at"), truncated = (root["truncated"] as? JsonPrimitive)?.contentOrNull == "true", voice = (root["voice"] as? JsonPrimitive)?.contentOrNull == "true")
            }
        } catch (e: Exception) {
            null
        }
    }
}
