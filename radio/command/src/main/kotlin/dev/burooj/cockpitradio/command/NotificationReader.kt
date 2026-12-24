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

    sealed interface NotificationListResult {
        data class Ok(
            val items: List<NotificationItem>,
        ) : NotificationListResult

        data object Cancelled : NotificationListResult

        data class Failed(
            val message: String,
        ) : NotificationListResult
    }

    suspend fun fetchNotifications(limit: Int = 20): NotificationListResult {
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
        return when (res) {
            is ToolResult.Done -> {
                val parsed = parseNotificationsOrNull(res.text)
                if (parsed == null) {
                    NotificationListResult.Failed("I couldn't read your notifications.")
                } else {
                    NotificationListResult.Ok(parsed)
                }
            }
            is ToolResult.Cancelled -> NotificationListResult.Cancelled
            is ToolResult.Declined -> NotificationListResult.Failed("I wasn't allowed to read your notifications.")
            is ToolResult.Failed -> {
                val detail = res.failure.message.trim()
                NotificationListResult.Failed(if (detail.isNotEmpty()) "I couldn't read your notifications: $detail" else "I couldn't read your notifications.")
            }
        }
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
        val tied =
            scored
                .filter { it.second >= topScore - 5 && it.second == topScore }
                .map { it.first }
                .sortedByDescending { it.timestamp }
        return if (tied.size == 1) {
            NotificationPick.Single(tied.first())
        } else {
            NotificationPick.Multiple(tied.take(3))
        }
    }

    /** The notifications from whoever, or whichever app, he names anywhere in [said]. All the latest when he names nobody. */
    fun pickMentioned(
        said: String,
        items: List<NotificationItem>,
    ): NotificationPick {
        val words = normalizeLabel(said).split(' ')
        // "Tell Tom that Anna is late" is for Tom
        val from = items.mapNotNull { item -> mentioned(item.title, words)?.let { item to it } }
        if (from.isNotEmpty()) return pickOf(from.filter { (_, at) -> at == from.minOf { it.second } }.map { it.first })
        val app = items.filter { item -> mentioned(item.appName, words) != null }
        if (app.isNotEmpty()) return if (app.size == 1) NotificationPick.Single(app.single()) else NotificationPick.Batch(app.latest(MAX_BATCH_READ))
        return if ("from" in words.dropLast(1)) NotificationPick.None else pickNotification(null, items)
    }

    private fun pickOf(items: List<NotificationItem>): NotificationPick =
        if (items.size == 1) NotificationPick.Single(items.single()) else NotificationPick.Multiple(items.latest(MOST_CHOICES))

    private fun List<NotificationItem>.latest(count: Int) = sortedByDescending { it.timestamp }.take(count)

    /** Where in [words] any part of [name] is. One letter may be off, as in "Sarah" for Sara. */
    private fun mentioned(
        name: String,
        words: List<String>,
    ): Int? {
        val parts = normalizeLabel(name).split(' ').filter { it.length > 2 && it !in NOT_NAMES }
        return words.indices.firstOrNull { at ->
            parts.any { part -> words[at] == part || (part.length >= 4 && words[at].length >= 4 && words[at][0] == part[0] && editDistanceAtMostOne(words[at], part)) }
        }
    }

    /** "I am running late" out of "tell Tom that I am running late", as he said it. Null when nothing follows the name. */
    fun wordsFor(
        said: String,
        item: NotificationItem,
    ): String? {
        val spoken = Regex("\\S+").findAll(said.trim()).toList()
        val at = mentioned(item.title, spoken.map { normalizeLabel(it.value).substringBefore(' ') }) ?: return null
        // "Reply to Tom's message and say …"
        var rest = spoken.drop(at + 1).dropWhile { normalizeLabel(it.value) in HIS_MESSAGE }
        if (rest.size > 1 && normalizeLabel(rest[0].value) == "and" && normalizeLabel(rest[1].value) in SAYING) rest = rest.drop(1)
        if (rest.isNotEmpty() && normalizeLabel(rest[0].value) in SAYING) rest = rest.drop(1)
        return rest.firstOrNull()?.let { said.trim().substring(it.range.first).trim() }?.ifEmpty { null }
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
        pick: (List<NotificationItem>) -> NotificationPick = { pickNotification(query, it) },
        emitAloudPiece: suspend (String) -> Unit,
    ): NotificationReadResult {
        val items =
            when (val listRes = fetchNotifications()) {
                is NotificationListResult.Ok -> listRes.items
                is NotificationListResult.Cancelled -> throw CancellationException()
                is NotificationListResult.Failed -> return NotificationReadResult.Failed(listRes.message)
            }
        if (items.isEmpty()) {
            return NotificationReadResult.NotFound("You have no notifications right now.")
        }
        val selected: List<NotificationItem> =
            when (val pick = pick(items)) {
                is NotificationPick.None -> {
                    return NotificationReadResult.NotFound(
                        "I couldn't find a notification from ${query ?: "them"}.",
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
                    val disambig = disambiguate(pick.items, headsetConnected = true, purpose = "Which notification")
                    return NotificationReadResult.Ambiguous(
                        question = disambig.prompt,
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
     * Replies to one notification. The phone tools show him the words and who gets them, and wait for his yes, so this
     * doesn't ask a second time.
     *
     * @param text what to answer the notification he meant. Null when he doesn't say.
     * @param show puts text on the screen without speaking it.
     */
    suspend fun replyWithConfirmation(
        pick: (List<NotificationItem>) -> NotificationPick,
        show: (String) -> Unit = {},
        text: suspend (NotificationItem) -> String?,
    ): NotificationReplyResult {
        val items =
            when (val listRes = fetchNotifications()) {
                is NotificationListResult.Ok -> listRes.items
                is NotificationListResult.Cancelled -> return NotificationReplyResult.Declined("Stopped before reading notifications.")
                is NotificationListResult.Failed -> return NotificationReplyResult.Failed(listRes.message)
            }
        val item =
            when (val picked = pick(items)) {
                is NotificationPick.Single -> picked.item
                is NotificationPick.Multiple -> askWhich(picked.items, show)
                is NotificationPick.Batch -> askWhich(picked.items.take(MOST_CHOICES), show)
                is NotificationPick.None -> return NotificationReplyResult.Failed("I couldn't find that notification.")
            } ?: return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
        val replyText = text(item)?.trim()
        if (replyText.isNullOrEmpty()) return NotificationReplyResult.Declined("Okay, I didn't send the reply.")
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

    suspend fun replyWithConfirmation(
        targetQuery: String?,
        replyText: String,
        show: (String) -> Unit = {},
    ): NotificationReplyResult = replyWithConfirmation({ pickNotification(targetQuery, it) }, show) { replyText }

    private suspend fun askWhich(
        items: List<NotificationItem>,
        show: (String) -> Unit,
    ): NotificationItem? {
        val choices = disambiguate(items, headsetState.connected.value, purpose = "Which notification do you want to reply to")
        if (choices.numbered) show(numberedList(items))
        val answer = questions.ask(text = choices.prompt, options = choices.options, freeText = false)
        return items.firstOrNull { answer == Answer.Picked(it.notificationId) }
    }

    fun parseNotificationsOrNull(raw: String): List<NotificationItem>? {
        val jsonText = raw.indexOf('{').takeIf { it >= 0 }?.let { raw.substring(it) } ?: return null
        val root = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null
        val arr = root["notifications"]?.jsonArray ?: return null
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

    fun parseNotifications(raw: String): List<NotificationItem> = parseNotificationsOrNull(raw).orEmpty()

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

    /** @property numbered the choices are "the first one" and so on, so he needs to see which is which. */
    data class Disambiguation(
        val prompt: String,
        val options: List<Option>,
        val numbered: Boolean,
    )

    companion object {
        const val MAX_BATCH_READ = 5
        private const val MOST_CHOICES = 3
        private val NOT_NAMES = setOf("the", "and", "new", "message", "messages", "notification", "from", "you", "your")
        private val HIS_MESSAGE = setOf("message", "text", "notification", "back")
        private val SAYING = setOf("saying", "that", "say", "with")

        /** For the screen only, never aloud. In the order of [ORDINALS]. */
        fun numberedList(items: List<NotificationItem>): String =
            items.withIndex().joinToString("\n") { (at, item) ->
                "${at + 1}. ${item.title.ifBlank { item.appName }}: ${item.bigText.ifBlank { item.text }.ifBlank { "No text." }}"
            }

        /**
         * Builds distinct voice-selectable choices for multiple notifications.
         * Never includes message text. Without a headset, never includes sender titles either.
         */
        fun disambiguate(
            candidates: List<NotificationItem>,
            headsetConnected: Boolean,
            purpose: String = "Which notification",
        ): Disambiguation {
            val baseLabels = candidates.map { it.title.ifBlank { it.appName } }
            val hasDuplicates = baseLabels.map(::normalizeLabel).toSet().size < baseLabels.size
            if (!headsetConnected || hasDuplicates) {
                val options =
                    candidates.mapIndexed { idx, item ->
                        val label = ORDINALS.getOrElse(idx) { "number ${idx + 1}" }
                        Option(item.notificationId, label)
                    }
                val joined = options.joinToString(" or ") { it.label }
                val distinctSenders = baseLabels.map(::normalizeLabel).toSet()
                val prompt =
                    if (headsetConnected && distinctSenders.size == 1 && baseLabels.first().isNotBlank()) {
                        "You have ${candidates.size} notifications from ${baseLabels.first()}. Do you want $joined?"
                    } else {
                        "$purpose: $joined?"
                    }
                return Disambiguation(prompt = prompt, options = options, numbered = true)
            }
            val options = candidates.mapIndexed { idx, item -> Option(item.notificationId, baseLabels[idx]) }
            return Disambiguation(
                prompt = "$purpose: ${baseLabels.joinToString(" or ")}?",
                options = options,
                numbered = false,
            )
        }
    }
}
