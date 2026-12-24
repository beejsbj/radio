package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.picks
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
 * Reads his notifications and answers them. [Sentence] works out whose he means; this asks when that isn't certain.
 *
 * Reads aloud only with a headset, and never moves to the speaker when it is unplugged. For a reply the phone tools ask
 * his yes, so this doesn't ask a second time.
 *
 * @param show puts text on the screen without speaking it.
 */
class NotificationReader(
    private val tools: PhoneTools,
    private val questions: Questions,
    private val headsetState: HeadsetState,
    private val speechStopHook: SpeechStopHook? = null,
    private val onActiveCall: (String?) -> Unit = {},
    private val show: (String) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }

    private sealed interface Inbox {
        class Items(
            val all: List<NotificationItem>,
        ) : Inbox

        class Unread(
            val message: String,
        ) : Inbox
    }

    private suspend fun inbox(): Inbox =
        when (val res = tools.resultFor(newCall("notification_list", buildJsonObject { put("limit", MOST_LISTED) }), onActiveCall).unlessStopped()) {
            is ToolResult.Done -> parseNotificationsOrNull(res.text)?.let(Inbox::Items) ?: Inbox.Unread("$UNREAD.")
            is ToolResult.Failed -> Inbox.Unread(res.failure.message.trim().let { if (it.isEmpty()) "$UNREAD." else "$UNREAD: $it" })
            is ToolResult.Declined, is ToolResult.Cancelled -> Inbox.Unread("I wasn't allowed to read your notifications.")
        }

    /**
     * Reads what he asks for in [said] aloud ONLY when a headset is connected. Without one, returns the text to display
     * silently plus one short spoken notice (B15).
     *
     * [onAllPiecesQueued] is invoked right after all chunks are emitted (so callers can close the reply stream),
     * and [awaitPlaybackEnd] keeps the headset-disconnect watcher active until queued speech finishes playing
     * (so pulling a headset out after queueing never moves private text to the speaker).
     */
    suspend fun read(
        said: String,
        onAllPiecesQueued: () -> Unit = {},
        awaitPlaybackEnd: suspend () -> Unit = {},
        emitAloudPiece: suspend (String) -> Unit,
    ): NotificationReadResult {
        val items =
            when (val inbox = inbox()) {
                is Inbox.Items -> inbox.all
                is Inbox.Unread -> return NotificationReadResult.Failed(inbox.message)
            }
        if (items.isEmpty()) return NotificationReadResult.NotFound(NONE)
        val meant = Sentence(said, items).toRead()
        val selected =
            when (val whom = meant.whom) {
                is Whom.Anybody -> whom.items.latest(meant.count ?: MOST_READ)
                is Whom.Named -> whichToRead(whom.items, meant.count)
                // On the screen he sees who it is from
                is Whom.Perhaps -> (if (headsetState.connected.value) sure(whom) else whom.items)?.let { whichToRead(it, meant.count) }
                is Whom.Absent -> return NotificationReadResult.NotFound(nothingFrom(whom.name))
                Whom.Unclear -> return NotificationReadResult.NotFound(UNCLEAR)
            } ?: return NotificationReadResult.NotFound("Okay, I didn't read anything.")

        val fullText = selected.joinToString("\n") { "From ${it.sender()}: ${it.body()}" }
        if (!headsetState.connected.value) {
            return NotificationReadResult.NoHeadset(
                displayText = fullText,
                spokenNotice = "No headset connected, so I'm showing ${if (selected.size == 1) "it" else "them"} on screen.",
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

    /** Without a headset, or when he said how many, there is nothing to ask. */
    private suspend fun whichToRead(
        items: List<NotificationItem>,
        count: Int?,
    ): List<NotificationItem>? =
        if (count != null || !headsetState.connected.value) items.latest(count ?: MOST_READ) else askWhich(items, "Which notification: ")?.let(::listOf)

    /**
     * Answers what he means in [said]. The phone tools show him the words and who gets them, and wait for his yes.
     *
     * @param words asks him what to say, when he only said to whom. Null when he doesn't want to after all.
     */
    suspend fun reply(
        said: String,
        words: suspend () -> String?,
    ): NotificationReplyResult {
        val items =
            when (val inbox = inbox()) {
                is Inbox.Items -> inbox.all
                is Inbox.Unread -> return NotificationReplyResult.Failed(inbox.message)
            }
        if (items.isEmpty()) return NotificationReplyResult.Failed(NONE)
        val sentence = Sentence(said, items)
        val meant = sentence.toAnswer()
        val from =
            when (val whom = meant.whom) {
                is Whom.Anybody -> whom.items
                is Whom.Named -> whom.items
                is Whom.Perhaps -> sure(whom) ?: return NotificationReplyResult.Declined(NOT_SENT)
                is Whom.Absent -> return NotificationReplyResult.Failed(nothingFrom(whom.name))
                Whom.Unclear -> return NotificationReplyResult.Failed(UNCLEAR)
            }
        if (from.isEmpty()) return NotificationReplyResult.Failed("I couldn't find that notification.")
        val answerable = from.filter { it.replyActionId != null }
        if (answerable.isEmpty()) return NotificationReplyResult.Failed("That notification doesn't allow a quick reply.")
        val those = if (meant.count == null) answerable else answerable.latest(1)
        // "I'm late to Tom", when Tom has written and somebody else would get it
        val mentioned = (meant.whom as? Whom.Anybody)?.mentioned.orEmpty().map { it.sender() }.toSet()
        if (mentioned.isNotEmpty() && mentioned != those.map { it.sender() }.toSet()) return NotificationReplyResult.Failed(UNCLEAR)
        val item =
            askWhich(those, "Which notification do you want to reply to: ")
                ?: return NotificationReplyResult.Declined(NOT_SENT)
        val text = (meant.words ?: words())?.trim()
        if (text.isNullOrEmpty()) return NotificationReplyResult.Declined(NOT_SENT)
        val args =
            buildJsonObject {
                put("action_id", item.replyActionId)
                put("text", text)
            }
        // His own word for them is only worth saying back when it can't be anybody else. The phone tools say when it isn't
        // the whole name
        val onlyOne = (meant.whom as? Whom.Named)?.items?.distinctBy { it.sender() }?.size == 1
        val knows = CallerKnows(harmless = if (meant.doubtful) false else null, whom = if (onlyOne) sentence.nameSaid(item) else null)
        return when (val res = tools.resultFor(newCall("notification_reply", args, knows), onActiveCall).unlessStopped()) {
            is ToolResult.Done -> NotificationReplyResult.Replied("Replied to ${item.sender()}.")
            is ToolResult.Declined, is ToolResult.Cancelled -> NotificationReplyResult.Declined(NOT_SENT)
            is ToolResult.Failed -> NotificationReplyResult.Failed(res.failure.message)
        }
    }

    /** Asks whether the one on the phone is who he meant. Null when it isn't. */
    private suspend fun sure(whom: Whom.Perhaps): List<NotificationItem>? {
        val heard = "I heard “${whom.heard}”."
        val senders = whom.items.distinctBy { it.sender() }
        val sender =
            if (senders.size > 1) {
                askWhich(senders, "$heard Did you mean ", orNeither = true)
            } else {
                senders.single().takeIf { questions.confirm("$heard Did you mean ${it.sender()}?", aloud = "$heard Did you mean the one on the screen?") }
            }
        return sender?.let { picked -> whom.items.filter { it.sender() == picked.sender() } }
    }

    /** One of the latest of [items], and him asked only when there are more. */
    private suspend fun askWhich(
        items: List<NotificationItem>,
        lead: String,
        orNeither: Boolean = false,
    ): NotificationItem? {
        val latest = items.latest(MOST_CHOICES)
        if (latest.size < 2) return latest.firstOrNull()
        val choices = disambiguate(latest, headsetState.connected.value, lead)
        if (choices.numbered) show(numberedList(latest))
        val options = if (orNeither) choices.options + NEITHER else choices.options
        val answer = questions.ask(text = choices.prompt, options = options, freeText = false)
        return latest.firstOrNull { answer.picks(it.notificationId) }
    }

    private fun List<NotificationItem>.latest(count: Int) = sortedByDescending { it.timestamp }.take(count.coerceAtMost(MOST_READ))

    private fun nothingFrom(name: String) = "I couldn't find a notification from $name."

    internal fun parseNotificationsOrNull(raw: String): List<NotificationItem>? {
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

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull?.takeUnless { it == "null" }

    /** @property numbered the choices are "the first one" and so on, so he needs to see which is which. */
    private class Choices(
        val prompt: String,
        val options: List<Option>,
        val numbered: Boolean,
    )

    private companion object {
        const val MOST_LISTED = 20
        const val MOST_READ = 5
        const val MOST_CHOICES = 3
        const val NONE = "You have no notifications right now."
        const val UNREAD = "I couldn't read your notifications"
        const val UNCLEAR = "I couldn't tell who that is for. Say who first, and then the message."
        const val NOT_SENT = "Okay, I didn't send the reply."

        fun NotificationItem.sender() = title.ifBlank { appName }

        fun NotificationItem.body() = bigText.ifBlank { text }.ifBlank { "No text." }

        /** For the screen only, never aloud. In the order of [ORDINALS]. */
        fun numberedList(items: List<NotificationItem>): String =
            items.withIndex().joinToString("\n") { (at, item) -> "${at + 1}. ${item.sender()}: ${item.body()}" }

        /**
         * Choices he can tell apart by voice. Never includes message text. Without a headset, never includes who they
         * are from either.
         */
        fun disambiguate(
            items: List<NotificationItem>,
            headsetConnected: Boolean,
            lead: String,
        ): Choices {
            val senders = items.map { it.sender() }
            val distinct = senders.map(::normalizeLabel).toSet().size
            val numbered = !headsetConnected || distinct < items.size
            val labels = if (numbered) items.indices.map { ORDINALS[it] } else senders
            val joined = labels.joinToString(" or ")
            return Choices(
                prompt = if (headsetConnected && distinct == 1) "You have ${items.size} notifications from ${senders.first()}. Do you want $joined?" else "$lead$joined?",
                options = items.mapIndexed { at, item -> Option(item.notificationId, labels[at]) },
                numbered = numbered,
            )
        }
    }
}
