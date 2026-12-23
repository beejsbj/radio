package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

sealed interface NotificationReadResult {
    data class ReadAloud(
        val item: NotificationItem,
        val spokenText: String,
    ) : NotificationReadResult

    data class NoHeadset(
        val message: String,
    ) : NotificationReadResult

    data class StoppedHeadsetRemoved(
        val message: String,
    ) : NotificationReadResult

    data class Ambiguous(
        val question: String,
        val candidates: List<NotificationItem>,
    ) : NotificationReadResult

    data class NotFound(
        val message: String,
    ) : NotificationReadResult

    data class Failed(
        val message: String,
    ) : NotificationReadResult
}

sealed interface NotificationReplyResult {
    data class Replied(
        val message: String,
    ) : NotificationReplyResult

    data class Declined(
        val message: String,
    ) : NotificationReplyResult

    data class Failed(
        val message: String,
    ) : NotificationReplyResult
}

/**
 * Lists notifications via [PhoneTools], picks the best match among similar ones,
 * enforces headset-only aloud reading (never moves to speaker on disconnect),
 * and requires YES before calling `notification_reply`.
 */
class NotificationReader(
    private val tools: PhoneTools,
    private val questions: Questions,
    private val headsetState: HeadsetState,
    private val speechStopHook: SpeechStopHook? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun listNotifications(limit: Int = 20): List<NotificationItem> {
        val res =
            tools.result(
                ToolCall(
                    callId = "cmd-notif-${UUID.randomUUID().toString().take(8)}",
                    name = "notification_list",
                    args = buildJsonObject { put("limit", limit) },
                ),
            )
        if (res !is ToolResult.Done) return emptyList()
        return parseNotifications(res.text)
    }

    /** Picks the matching notification from [items] based on [query]. */
    fun pickNotification(
        query: String?,
        items: List<NotificationItem>,
    ): NotificationPick {
        if (items.isEmpty()) return NotificationPick.None
        if (query.isNullOrBlank()) {
            return if (items.size == 1) NotificationPick.Single(items.first()) else NotificationPick.Multiple(items.take(3))
        }
        val q = normalizeLabel(query)
        val qTokens = q.split(' ').filter { it.length > 1 }.toSet()

        val scored =
            items.map { item ->
                val titleNorm = normalizeLabel(item.title)
                val appNorm = normalizeLabel(item.appName)
                val bodyNorm = normalizeLabel("${item.text} ${item.bigText}")
                var score = 0
                if (titleNorm == q) score += 100
                if (q.isNotBlank() && " $titleNorm ".contains(" $q ")) score += 60
                if (q.isNotBlank() && titleNorm.contains(q)) score += 35
                if (q.isNotBlank() && appNorm == q) score += 50
                if (q.isNotBlank() && appNorm.contains(q)) score += 25
                if (qTokens.isNotEmpty()) {
                    val titleTokens = titleNorm.split(' ').toSet()
                    val bodyTokens = bodyNorm.split(' ').toSet()
                    score += titleTokens.intersect(qTokens).size * 20
                    score += bodyTokens.intersect(qTokens).size * 5
                }
                item to score
            }.filter { it.second > 0 }
                .sortedByDescending { it.second }

        if (scored.isEmpty()) return NotificationPick.None
        val topScore = scored.first().second
        val tied = scored.filter { it.second >= topScore - 5 && it.second == topScore }.map { it.first }
        return if (tied.size == 1) {
            NotificationPick.Single(tied.first())
        } else {
            NotificationPick.Multiple(tied.take(3))
        }
    }

    /**
     * Reads the matching notification aloud ONLY when a headset is connected.
     * If no headset is connected, refuses to emit aloud content.
     */
    suspend fun readMatching(
        query: String?,
        emitAloudPiece: suspend (String) -> Unit,
    ): NotificationReadResult {
        val items = listNotifications()
        if (items.isEmpty()) {
            return NotificationReadResult.NotFound("You have no notifications right now.")
        }
        val picked =
            when (val pick = pickNotification(query, items)) {
                is NotificationPick.None -> {
                    return NotificationReadResult.NotFound(
                        if (query.isNullOrBlank()) "You have no notifications right now." else "I couldn't find a notification from $query.",
                    )
                }

                is NotificationPick.Multiple -> {
                    val options = pick.items.joinToString(" or ") { it.title.ifBlank { it.appName } }
                    return NotificationReadResult.Ambiguous(
                        question = "Which notification: $options?",
                        candidates = pick.items,
                    )
                }

                is NotificationPick.Single -> pick.item
            }

        if (!headsetState.connected.value) {
            return NotificationReadResult.NoHeadset("I only read notifications aloud on a headset. Connect a headset first.")
        }

        val body = picked.bigText.ifBlank { picked.text }.ifBlank { "No text." }
        val sender = picked.title.ifBlank { picked.appName }
        val fullText = "From $sender: $body"
        val words = fullText.split(' ')

        // Watch headset connection while streaming words; stop immediately on disconnect.
        var removed = false
        try {
            coroutineScope {
                val watcher =
                    launch {
                        headsetState.connected.first { !it }
                        removed = true
                        speechStopHook?.stopNow()
                    }
                for (chunk in words.chunked(8)) {
                    if (!headsetState.connected.value || removed) {
                        removed = true
                        speechStopHook?.stopNow()
                        break
                    }
                    emitAloudPiece(chunk.joinToString(" ") + " ")
                }
                watcher.cancel()
            }
        } catch (_: CancellationException) {
            if (removed) {
                return NotificationReadResult.StoppedHeadsetRemoved("Headset disconnected, so I stopped reading.")
            }
            throw CancellationException()
        }

        return if (removed || !headsetState.connected.value) {
            speechStopHook?.stopNow()
            NotificationReadResult.StoppedHeadsetRemoved("Headset disconnected, so I stopped reading.")
        } else {
            NotificationReadResult.ReadAloud(picked, fullText)
        }
    }

    /** Replies to the matching notification ONLY after an explicit YES answer via [Questions]. */
    suspend fun replyWithConfirmation(
        targetQuery: String?,
        replyText: String,
    ): NotificationReplyResult {
        val items = listNotifications()
        val pick = pickNotification(targetQuery, items)
        val item =
            when (pick) {
                is NotificationPick.Single -> pick.item
                is NotificationPick.Multiple -> {
                    val names = pick.items.joinToString(" or ") { it.title.ifBlank { it.appName } }
                    return NotificationReplyResult.Failed("I found more than one notification: $names. Which one?")
                }

                is NotificationPick.None -> {
                    return NotificationReplyResult.Failed("I couldn't find that notification.")
                }
            }
        val actionId =
            item.replyActionId
                ?: return NotificationReplyResult.Failed("That notification doesn't allow a quick reply.")
        val sender = item.title.ifBlank { item.appName }
        val confirmed = questions.confirm("Reply to $sender saying \"$replyText\"?")
        if (!confirmed) {
            return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
        }
        val res =
            tools.result(
                ToolCall(
                    callId = "cmd-reply-${UUID.randomUUID().toString().take(8)}",
                    name = "notification_reply",
                    args =
                        buildJsonObject {
                            put("action_id", actionId)
                            put("text", replyText)
                        },
                ),
            )
        return when (res) {
            is ToolResult.Done -> NotificationReplyResult.Replied("Replied to $sender.")
            is ToolResult.Declined -> NotificationReplyResult.Declined("Okay, I didn't send the reply.")
            is ToolResult.Cancelled -> NotificationReplyResult.Declined("Stopped before replying.")
            is ToolResult.Failed -> NotificationReplyResult.Failed(res.failure.message)
        }
    }

    fun parseNotifications(raw: String): List<NotificationItem> {
        val jsonText = raw.indexOf('{').takeIf { it >= 0 }?.let { raw.substring(it) } ?: return emptyList()
        val root = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return emptyList()
        val arr = root["notifications"]?.jsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = obj.str("notification_id") ?: return@mapNotNull null
            val replyAction =
                obj["actions"]?.jsonArray
                    ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                    ?.firstOrNull { it["accepts_text"]?.jsonPrimitive?.booleanOrNull == true }
                    ?.str("action_id")
            NotificationItem(
                notificationId = id,
                packageName = obj.str("package_name").orEmpty(),
                appName = obj.str("app_name").orEmpty(),
                title = obj.str("title").orEmpty(),
                text = obj.str("text").orEmpty(),
                bigText = obj.str("big_text").orEmpty(),
                timestamp = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L,
                replyActionId = replyAction,
            )
        }
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull?.takeUnless { it == "null" }

    sealed interface NotificationPick {
        data class Single(
            val item: NotificationItem,
        ) : NotificationPick

        data class Multiple(
            val items: List<NotificationItem>,
        ) : NotificationPick

        data object None : NotificationPick
    }
}
