package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Option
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
        val items: List<NotificationItem>,
        val spokenText: String,
    ) : NotificationReadResult

    /** B15: No headset connected -> show notification text silently on screen and speak only one short sentence. */
    data class NoHeadset(
        val displayText: String,
        val spokenNotice: String,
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
 * and lets `PhoneTools` (`ToolRunner` + `PhoneJudge`) ask YES once before `notification_reply` (A3).
 */
class NotificationReader(
    private val tools: PhoneTools,
    private val questions: Questions,
    private val headsetState: HeadsetState,
    private val speechStopHook: SpeechStopHook? = null,
    private val onActiveCall: (String?) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun listNotifications(limit: Int = 20): List<NotificationItem> {
        val callId = "cmd-notif-${UUID.randomUUID().toString().take(8)}"
        onActiveCall(callId)
        val res =
            try {
                tools.result(
                    ToolCall(
                        callId = callId,
                        name = "notification_list",
                        args = buildJsonObject { put("limit", limit) },
                    ),
                )
            } catch (e: CancellationException) {
                tools.cancel(callId)
                throw e
            } finally {
                onActiveCall(null)
            }
        if (res !is ToolResult.Done) return emptyList()
        return parseNotifications(res.text)
    }

    /** Picks the matching notification(s) from [items] based on [query]. */
    fun pickNotification(
        query: String?,
        items: List<NotificationItem>,
    ): NotificationPick {
        if (items.isEmpty()) return NotificationPick.None
        if (query.isNullOrBlank()) {
            // B15: "Read my notifications" goes through the latest 5 instead of asking which.
            val latest = items.sortedByDescending { it.timestamp }.take(MAX_BATCH_READ)
            return if (latest.size == 1) NotificationPick.Single(latest.first()) else NotificationPick.Batch(latest)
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

        if (scored.isEmpty()) {
            // Safe fuzzy match for single-word names (len >= 4, edit distance <= 1), e.g. ASR "Sarah" -> "Sara".
            if (!q.contains(' ') && q.length >= 4) {
                val fuzzy =
                    items.filter { item ->
                        normalizeLabel(item.title)
                            .split(' ')
                            .any { token -> token.length >= 4 && editDistanceAtMostOne(q, token) }
                    }
                return when (fuzzy.size) {
                    1 -> NotificationPick.Single(fuzzy.first())
                    in 2..Int.MAX_VALUE -> NotificationPick.Multiple(fuzzy.take(3))
                    else -> NotificationPick.None
                }
            }
            return NotificationPick.None
        }
        val topScore = scored.first().second
        val tied = scored.filter { it.second >= topScore - 5 && it.second == topScore }.map { it.first }
        return if (tied.size == 1) {
            NotificationPick.Single(tied.first())
        } else {
            NotificationPick.Multiple(tied.take(3))
        }
    }

    /**
     * Reads matching notification(s) aloud ONLY when a headset is connected.
     * When no headset is connected, returns the text to display silently plus one short spoken notice (B15).
     *
     * [onAllPiecesQueued] is invoked right after all chunks are emitted (so callers can close the reply stream),
     * and [awaitPlaybackEnd] keeps the headset-disconnect watcher active until queued speech finishes playing
     * (so pulling a headset out after queueing never moves private text to the speaker).
     */
    suspend fun readMatching(
        query: String?,
        onAllPiecesQueued: () -> Unit = {},
        awaitPlaybackEnd: suspend () -> Unit = {},
        emitAloudPiece: suspend (String) -> Unit,
    ): NotificationReadResult {
        val items = listNotifications()
        if (items.isEmpty()) {
            return NotificationReadResult.NotFound("You have no notifications right now.")
        }
        val selected: List<NotificationItem> =
            when (val pick = pickNotification(query, items)) {
                is NotificationPick.None -> {
                    return NotificationReadResult.NotFound(
                        if (query.isNullOrBlank()) "You have no notifications right now." else "I couldn't find a notification from $query.",
                    )
                }

                is NotificationPick.Multiple -> {
                    // Security: never speak notification titles aloud when no headset is connected.
                    if (!headsetState.connected.value) {
                        val summary =
                            pick.items.joinToString("\n") { item ->
                                val sender = item.title.ifBlank { item.appName }
                                val body = item.bigText.ifBlank { item.text }.ifBlank { "No text." }
                                "From $sender: $body"
                            }
                        return NotificationReadResult.NoHeadset(
                            displayText = summary,
                            spokenNotice = "No headset connected, so I'm showing them on screen.",
                        )
                    }
                    val options = pick.items.joinToString(" or ") { it.title.ifBlank { it.appName } }
                    return NotificationReadResult.Ambiguous(
                        question = "Which notification: $options?",
                        candidates = pick.items,
                    )
                }

                is NotificationPick.Single -> listOf(pick.item)
                is NotificationPick.Batch -> pick.items
            }

        val fullText =
            selected.joinToString("\n") { item ->
                val body = item.bigText.ifBlank { item.text }.ifBlank { "No text." }
                val sender = item.title.ifBlank { item.appName }
                "From $sender: $body"
            }

        if (!headsetState.connected.value) {
            return NotificationReadResult.NoHeadset(
                displayText = fullText,
                spokenNotice = "No headset connected, so I'm showing it on screen.",
            )
        }

        val words = fullText.replace('\n', ' ').split(' ').filter { it.isNotBlank() }
        var removed = false
        try {
            coroutineScope {
                var playbackJob: kotlinx.coroutines.Job? = null
                val watcher =
                    launch {
                        headsetState.connected.first { !it }
                        removed = true
                        speechStopHook?.stopNow()
                        playbackJob?.cancel()
                    }
                for (chunk in words.chunked(8)) {
                    if (!headsetState.connected.value || removed) {
                        removed = true
                        speechStopHook?.stopNow()
                        break
                    }
                    emitAloudPiece(chunk.joinToString(" ") + " ")
                }
                onAllPiecesQueued()
                if (!removed && headsetState.connected.value) {
                    // Stay watching until queued speech finishes playing or headset disconnects.
                    val waitJob = launch { awaitPlaybackEnd() }
                    playbackJob = waitJob
                    if (removed || !headsetState.connected.value) {
                        waitJob.cancel()
                    } else {
                        waitJob.join()
                    }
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
            NotificationReadResult.ReadAloud(selected, fullText)
        }
    }

    /**
     * Replies to the matching notification.
     *
     * A3: Does NOT call `questions.confirm(...)` itself because `PhoneTools` (`ToolRunner` + `PhoneJudge`)
     * already asks once before executing `notification_reply`.
     * A11: When multiple notifications match, asks which one with options and continues directly to reply.
     */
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
                    val answer =
                        questions.ask(
                            text = "Which notification do you want to reply to?",
                            options = pick.items.map { Option(it.notificationId, it.title.ifBlank { it.appName }) },
                            freeText = false,
                        )
                    if (answer !is Answer.Picked) return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
                    pick.items.firstOrNull { it.notificationId == answer.optionId }
                        ?: return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
                }

                is NotificationPick.Batch -> {
                    val answer =
                        questions.ask(
                            text = "Which notification do you want to reply to?",
                            options = pick.items.take(3).map { Option(it.notificationId, it.title.ifBlank { it.appName }) },
                            freeText = false,
                        )
                    if (answer !is Answer.Picked) return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
                    pick.items.firstOrNull { it.notificationId == answer.optionId }
                        ?: return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
                }

                is NotificationPick.None -> {
                    return NotificationReplyResult.Failed("I couldn't find that notification.")
                }
            }
        val actionId =
            item.replyActionId
                ?: return NotificationReplyResult.Failed("That notification doesn't allow a quick reply.")
        val sender = item.title.ifBlank { item.appName }
        val callId = "cmd-reply-${UUID.randomUUID().toString().take(8)}"
        onActiveCall(callId)
        val res =
            try {
                tools.result(
                    ToolCall(
                        callId = callId,
                        name = "notification_reply",
                        args =
                            buildJsonObject {
                                put("action_id", actionId)
                                put("text", replyText)
                            },
                    ),
                )
            } catch (e: CancellationException) {
                tools.cancel(callId)
                throw e
            } finally {
                onActiveCall(null)
            }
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

    private fun editDistanceAtMostOne(
        a: String,
        b: String,
    ): Boolean {
        if (a == b) return true
        val diff = a.length - b.length
        if (diff > 1 || diff < -1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++
                j++
            } else {
                edits++
                if (edits > 1) return false
                when {
                    diff > 0 -> i++
                    diff < 0 -> j++
                    else -> {
                        i++
                        j++
                    }
                }
            }
        }
        return edits + (a.length - i) + (b.length - j) <= 1
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull?.takeUnless { it == "null" }

    sealed interface NotificationPick {
        data class Single(
            val item: NotificationItem,
        ) : NotificationPick

        data class Multiple(
            val items: List<NotificationItem>,
        ) : NotificationPick

        data class Batch(
            val items: List<NotificationItem>,
        ) : NotificationPick

        data object None : NotificationPick
    }

    companion object {
        const val MAX_BATCH_READ = 5
    }
}
