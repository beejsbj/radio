package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.LiveRefusal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * The live voice's wire (T-225): the provider's realtime WebSocket, as live mode uses it. Burooj's turn goes in
 * as text (recognised on the phone: his voice never leaves it); the reply comes back as 24 kHz mono PCM16 and
 * the words it said. The call's context goes in as system messages, and the live voice's read tools are
 * function calls whose output the phone sends back (T-226). Pure, so it is tested without a socket.
 */
object LiveProtocol {
    /** The reply's audio: what the provider sends, 24 kHz mono 16-bit. */
    const val SAMPLE_RATE = 24_000

    private val json = Json { ignoreUnknownKeys = true }

    /** What one of Burooj's turns sends: the words as a user message, then a request for a spoken reply. */
    fun say(text: String): List<String> = listOf(message("user", text), reply())

    /** Context from the call (T-226): a hand-off's progress or result, as a system message. Alone it changes only
     *  what the live voice knows; followed by [reply], the live voice says it. */
    fun context(text: String): String = message("system", text)

    /** Ask for a spoken reply to what the conversation holds now. */
    fun reply(): String = buildJsonObject { put("type", "response.create") }.toString()

    /** A read tool's [output] (JSON text) for the live voice's call [callId] (T-226). */
    fun toolOutput(callId: String, output: String): String = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", callId)
            put("output", output)
        }
    }.toString()

    private fun message(role: String, text: String): String = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "message")
            put("role", role)
            putJsonArray("content") {
                add(buildJsonObject { put("type", "input_text"); put("text", text) })
            }
        }
    }.toString()

    /** Stop the reply under way (the call ends, or Burooj talks over it). */
    fun cancel(): String = buildJsonObject { put("type", "response.cancel") }.toString()

    /** What a frame from the provider means to the call. */
    fun read(frame: String): LiveServerEvent {
        val o = runCatching { json.parseToJsonElement(frame).jsonObject }.getOrNull() ?: return LiveServerEvent.Damaged
        return when (o.text("type")) {
            "response.output_audio.delta" -> {
                val value = o.text("delta") ?: return LiveServerEvent.Damaged
                val pcm = runCatching { Base64.getDecoder().decode(value) }.getOrNull()
                if (pcm == null || pcm.isEmpty() || pcm.size % 2 != 0) LiveServerEvent.Damaged
                else LiveServerEvent.Audio(pcm, o.part())
            }
            "response.output_audio.done" -> LiveServerEvent.AudioDone(o.part())
            "response.output_audio_transcript.done" -> {
                val words = o.text("transcript")
                if (words.isNullOrBlank()) LiveServerEvent.Damaged else LiveServerEvent.Said(words, o.part())
            }
            "response.function_call_arguments.done" -> {
                val callId = o.text("call_id")
                val name = o.text("name")
                if (callId == null || name == null) LiveServerEvent.Other
                else LiveServerEvent.ToolCall(callId, name, if ("arguments" in o) o.text("arguments").orEmpty() else "{}")
            }
            "response.done" -> {
                val response = o["response"] as? JsonObject
                val details = response?.get("status_details") as? JsonObject
                val reason = details?.text("reason")
                when (response?.text("status")) {
                    "failed" -> {
                        val error = details?.get("error") as? JsonObject
                        LiveServerEvent.ReplyDone(refusal(error?.text("code"), error?.text("type")))
                    }
                    // Cut by the provider (T-343): its turn must reach the bot, as after a refusal. One this phone
                    // cancelled (client_cancelled) is Burooj's own stop, already handled. turn_detection is left unset
                    // (live.py mint) because no audio goes up to the provider. If mic audio is ever streamed up (barge-in,
                    // T-217), set turn_detection to null explicitly, or every interruption reads as turn_detected below
                    // and drops the call to direct.
                    "incomplete" -> LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = cutReason(reason))
                    "cancelled" -> if (reason == "client_cancelled") LiveServerEvent.ReplyDone(null, clientCancelled = true)
                        else LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = cutReason(reason))
                    "completed" -> LiveServerEvent.ReplyDone(null)
                    else -> LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = "other")
                }
            }
            "error" -> {
                val error = o["error"] as? JsonObject
                val code = error?.text("code")
                // Cancelling a reply that had just ended is not a fault of the live voice.
                if (code == "response_cancel_not_active") LiveServerEvent.Other
                else LiveServerEvent.Failed(refusal(code, error?.text("type")))
            }
            else -> LiveServerEvent.Other
        }
    }

    /** Why the provider refused, from its error's code and type. Anything else is as good as no network. */
    fun refusal(code: String?, type: String?): LiveRefusal = when {
        // A project's hard spend limit is the credit running out too (PR #36 round 3), and credit_balance_exhausted
        // is what the provider sends once the prepaid balance is gone (T-343).
        code == "insufficient_quota" || code == "credit_balance_exhausted" || type == "insufficient_quota" ||
            code?.contains("billing") == true || code?.contains("spend_limit") == true ->
            LiveRefusal.Credit
        code == "rate_limit_exceeded" || type == "rate_limit_error" -> LiveRefusal.Quota
        code == "invalid_api_key" || type == "authentication_error" || code == "session_expired" -> LiveRefusal.Key
        else -> LiveRefusal.Network
    }

    /** Why the provider cut a reply, as one of its documented reasons: safe to log, as it never carries what was said. */
    private fun cutReason(reason: String?): String =
        reason?.takeIf { it in setOf("turn_detected", "max_output_tokens", "content_filter") } ?: "other"

    // A bad identity must not interrupt playback or match another part. Preserve the
    // single anonymous stream only when the frame has no identifying fields at all.
    private fun JsonObject.part(): LiveAudioPart? {
        if ("item_id" !in this && "content_index" !in this && "response_id" !in this && "output_index" !in this) {
            return LiveAudioPart.Anonymous
        }
        fun index(name: String) = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.content?.toIntOrNull()?.takeIf { it >= 0 }
        val item = text("item_id")?.takeIf { it.isNotBlank() } ?: return null
        val content = index("content_index") ?: return null
        val response = text("response_id")?.takeIf { it.isNotBlank() }
        val output = index("output_index")
        if (("response_id" in this && response == null) || ("output_index" in this && output == null)) return null
        return LiveAudioPart(item, content, response, output)
    }

    private fun JsonObject.text(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** Identity within one response.create. Never included in feedback. */
data class LiveAudioPart(val itemId: String, val contentIndex: Int, val responseId: String?, val outputIndex: Int?) {
    companion object {
        val Anonymous = LiveAudioPart("", -1, null, null)
    }
}

/** A frame from the live voice, as the call reads it. */
sealed interface LiveServerEvent {
    /** Some of the reply's audio, PCM16 at [LiveProtocol.SAMPLE_RATE]. */
    class Audio(val pcm16: ByteArray, val part: LiveAudioPart?) : LiveServerEvent
    /** The part's audio has all arrived (it may still be playing). */
    data class AudioDone(val part: LiveAudioPart? = LiveAudioPart.Anonymous) : LiveServerEvent
    /** The words the reply said. */
    data class Said(val text: String, val part: LiveAudioPart? = LiveAudioPart.Anonymous) : LiveServerEvent
    /** The live voice calls one of its read tools (T-226): [arguments] is JSON text. Its reply waits for the output. */
    data class ToolCall(val callId: String, val name: String, val arguments: String) : LiveServerEvent
    /** The reply is over; [refused] when the provider failed it, and [cut] names why when the provider cut it short. */
    data class ReplyDone(val refused: LiveRefusal?, val cut: String? = null, val clientCancelled: Boolean = false) : LiveServerEvent
    /** The provider refused: live mode is lost for this call. */
    data class Failed(val reason: LiveRefusal) : LiveServerEvent
    /** An unreadable frame, invalid PCM16 or missing words invalidate an active reply. */
    data object Damaged : LiveServerEvent
    data object Other : LiveServerEvent
}
