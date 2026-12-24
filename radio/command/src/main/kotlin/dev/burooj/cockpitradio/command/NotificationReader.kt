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

    /**
     * The notifications from whoever [query] names, such as "Sam" or "the last". Only names count, not what the messages
     * say: one that mentions Sam is not from Sam.
     */
    fun pickNotification(
        query: String?,
        items: List<NotificationItem>,
        newest: Boolean = false,
    ): NotificationPick {
        val said = normalizeLabel(query.orEmpty()).split(' ').filter { it.length > 1 }
        val who = said.filter { it !in SKIPPED && it !in NOBODY }
        val pick =
            when {
                items.isEmpty() -> NotificationPick.None()
                // B15: "Read my notifications" goes through the latest 5 instead of asking which.
                who.isEmpty() -> items.latest(MAX_BATCH_READ).let { if (it.size == 1) NotificationPick.Single(it.first()) else NotificationPick.Batch(it) }
                else -> {
                    val exact = items.filter { isCalled(it, who, String::equals) }
                    val from =
                        exact
                            .filter { normalizeLabel(it.title) == who.joinToString(" ") }
                            .ifEmpty { exact }
                            .ifEmpty { items.filter { isCalled(it, who, ::soundsLike) } }
                            .ifEmpty { items.filter { item -> partsOf(item.appName).any { it in who } } }
                    if (from.isEmpty()) NotificationPick.None(query) else pickOf(from)
                }
            }
        return if (newest || said.any { it in LAST }) pick.newest() else pick
    }

    /** "Anna" and "Anna Berg" are called the same, "Anna Berg" and "Anna Smith" are not. */
    private fun isCalled(
        item: NotificationItem,
        who: List<String>,
        same: (String, String) -> Boolean,
    ): Boolean {
        val name = partsOf(item.title)
        val person = who - partsOf(item.appName).toSet()
        if (name.isEmpty() || person.isEmpty()) return false
        return person.all { said -> name.any { same(said, it) } } || name.all { part -> person.any { same(it, part) } }
    }

    /** What to read for "what did Tom say" or "any messages". Nobody's when he names someone who hasn't written. */
    fun pickToRead(
        said: String,
        items: List<NotificationItem>,
    ): NotificationPick {
        val words = wordsOf(said).map { it.first }
        val named =
            words.indices
                .filter { words[it] in BEFORE_A_NAME }
                .mapNotNull { lead -> nextWord(words, lead) }
                .filter { words[it] !in NOBODY }
                .distinct()
        val places = named.ifEmpty { words.indices.filter { words[it].length > 2 } }
        val pick =
            from(items, words, places)
                ?: inApp(items, words, places)
                ?: if (named.isEmpty()) pickNotification(null, items) else NotificationPick.None(words[named.first()])
        return if (words.any { it in LAST }) pick.newest() else pick
    }

    /** Whom to answer for "tell Tom that Anna is late". That is Tom, or nobody when he hasn't written. Never Anna. */
    fun pickToAnswer(
        said: String,
        items: List<NotificationItem>,
    ): NotificationPick {
        val words = wordsOf(said).map { it.first }
        val whom = addressee(words)
        val pick =
            when (whom) {
                is Addressee.Named ->
                    from(items, words, listOf(whom.at)) ?: inApp(items, words, listOf(whom.at)) ?: NotificationPick.None(words[whom.at])
                is Addressee.Nobody -> {
                    val app = (whom.at until whom.content(words)).filter { it > 0 && words[it - 1] in setOf("on", "in") }
                    inApp(items, words, app) ?: pickNotification(null, items)
                }
                Addressee.Unclear -> NotificationPick.None()
            }
        return if (words.take(whom.at).any { it in LAST }) pick.newest() else pick
    }

    private sealed interface Addressee {
        /** Where in the sentence. */
        val at: Int

        data class Named(
            override val at: Int,
        ) : Addressee

        /** "Tell them", "reply to the last message". */
        data class Nobody(
            override val at: Int,
        ) : Addressee {
            /** Where what he wants to say begins. The end when that can't be told. */
            fun content(words: List<String>): Int {
                if (words.getOrNull(at) in THEM) return at + 1
                return (at..words.lastIndex).firstOrNull { words[it] in SAYING && words.getOrNull(it + 1) !in A_MESSAGE } ?: words.size
            }
        }

        data object Unclear : Addressee {
            override val at = 0
        }
    }

    private fun addressee(words: List<String>): Addressee {
        val lead = words.indexOfFirst { it in ANSWERING }
        if (lead < 0) return Addressee.Unclear
        // "Say hi to Tom", "send a thank you to Tom"
        if (words[lead] == "say" || (words[lead] == "send" && words.getOrNull(lead + 1) in setOf("a", "an", "the", "my"))) {
            val to = words.lastIndexOf("to")
            return if (to > lead && to < words.lastIndex) namedAt(words, nextWord(words, to) ?: to) else Addressee.Unclear
        }
        val next = nextWord(words, lead) ?: return Addressee.Nobody(lead + 1)
        if (words[next] in NOBODY) {
            // "Reply to the message from Tom saying …"
            val end = Addressee.Nobody(next).content(words)
            (next until end).firstOrNull { words[it] == "from" }?.let { nextWord(words, it) }?.let { return namedAt(words, it) }
        }
        return namedAt(words, next)
    }

    private fun namedAt(
        words: List<String>,
        at: Int,
    ) = if (words[at] in NOBODY) Addressee.Nobody(at) else Addressee.Named(at)

    private fun nextWord(
        words: List<String>,
        after: Int,
    ): Int? = (after + 1..words.lastIndex).firstOrNull { words[it] !in SKIPPED }

    /** Those whose sender is named at one of [places]. The earliest one named, and the fullest name. */
    private fun from(
        items: List<NotificationItem>,
        words: List<String>,
        places: List<Int>,
    ): NotificationPick? {
        for (same in listOf<(String, String) -> Boolean>(String::equals, ::soundsLike)) {
            for (at in places) {
                val named = items.filter { item -> partsOf(item.title).any { same(words[at], it) } }
                if (named.isEmpty()) continue
                val length = named.maxOf { nameEnd(it.title, words, at) }
                return pickOf(named.filter { nameEnd(it.title, words, at) == length })
            }
        }
        return null
    }

    private fun inApp(
        items: List<NotificationItem>,
        words: List<String>,
        places: List<Int>,
    ): NotificationPick? {
        val found = items.filter { item -> places.any { words[it] in partsOf(item.appName) } }
        return when (found.size) {
            0 -> null
            1 -> NotificationPick.Single(found.single())
            else -> NotificationPick.Batch(found.latest(MAX_BATCH_READ))
        }
    }

    private fun NotificationPick.newest(): NotificationPick =
        when (this) {
            is NotificationPick.Multiple -> NotificationPick.Single(items.maxBy { it.timestamp })
            is NotificationPick.Batch -> NotificationPick.Single(items.maxBy { it.timestamp })
            is NotificationPick.Single, is NotificationPick.None -> this
        }

    private fun pickOf(items: List<NotificationItem>): NotificationPick =
        if (items.size == 1) NotificationPick.Single(items.single()) else NotificationPick.Multiple(items.latest(MOST_CHOICES))

    private fun List<NotificationItem>.latest(count: Int) = sortedByDescending { it.timestamp }.take(count)

    /** Each word he said without what hangs on it, so "Tom's" is "tom", and where it is in the sentence. */
    private fun wordsOf(said: String): List<Pair<String, IntRange>> =
        Regex("\\S+").findAll(said).map { normalizeLabel(it.value).substringBefore(' ') to it.range }.filter { it.first.isNotEmpty() }.toList()

    private fun partsOf(name: String): List<String> = normalizeLabel(name).split(' ').filter { part -> part !in NOT_NAMES && part.any(Char::isLetter) }

    /** One letter may be off, as in "Sarah" for Sara. */
    private fun soundsLike(
        said: String,
        name: String,
    ) = said == name || (name.length >= 4 && said.length >= 4 && said[0] == name[0] && editDistanceAtMostOne(said, name))

    /** Where the sentence goes on after the name that begins at [at]. "Anna Smith" is one name when that is the sender. */
    private fun nameEnd(
        name: String,
        words: List<String>,
        at: Int,
    ): Int {
        val parts = partsOf(name)
        var part = parts.indexOfFirst { it == words[at] }
        if (part < 0) part = parts.indexOfFirst { soundsLike(words[at], it) }
        if (part < 0) return at
        var end = at + 1
        while (end < words.size) {
            val next = (part + 1..parts.lastIndex).firstOrNull { parts[it] == words[end] || (soundsLike(words[end], parts[it]) && words.getOrNull(end + 1) in SAYING) }
            part = next ?: break
            end++
        }
        return end
    }

    /** "I am running late" out of "tell Tom that I am running late", as he said it. Null when he gives no words. */
    fun wordsFor(
        said: String,
        item: NotificationItem,
    ): String? {
        val spoken = wordsOf(said)
        val words = spoken.map { it.first }
        val whom = addressee(words)
        var at =
            when (whom) {
                is Addressee.Named -> maxOf(nameEnd(item.title, words, whom.at), whom.at + 1)
                is Addressee.Nobody -> whom.content(words)
                Addressee.Unclear -> return null
            }

        fun saysNext(from: Int) = words.getOrNull(from) in SAYING || (words.getOrNull(from) == "and" && words.getOrNull(from + 1) in SAYING)

        val lead = words[words.indexOfFirst { it in ANSWERING }]
        // "Reply to Tom's message and say …", but not "tell Tom message me later"
        val his = at in 1..words.size && normalizeLabel(said.substring(spoken[at - 1].second)).endsWith(" s")
        if (words.getOrNull(at) in A_MESSAGE && (his || saysNext(at + 1))) at++
        if (words.getOrNull(at) == "back" && (lead != "tell" || saysNext(at + 1))) at++
        if (lead == "let" && words.getOrNull(at) == "know") at++
        if (words.getOrNull(at) == "and" && words.getOrNull(at + 1) in SAYING) at++
        // "Tell Sam that's great" is one of his words, not "tell Sam that …"
        if (words.getOrNull(at) in SAYING && normalizeLabel(said.substring(spoken[at].second)) == words[at]) at++
        return spoken.getOrNull(at)?.let { said.substring(it.second.first).trim() }?.ifEmpty { null }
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
                        "I couldn't find a notification from ${pick.from ?: query ?: "them"}.",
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
                is NotificationPick.None ->
                    return NotificationReplyResult.Failed(picked.from?.let { "I couldn't find a notification from $it." } ?: "I couldn't find that notification.")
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

        /** @property from whom he named, when there is nothing from them. */
        data class None(
            val from: String? = null,
        ) : NotificationPick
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
        private val A_MESSAGE = setOf("message", "text", "notification")
        private val SAYING = setOf("saying", "that", "say", "with")
        private val LAST = setOf("last", "latest", "newest")
        private val THEM = setOf("them", "him", "her", "everyone", "everybody")

        /** Whom he answers follows one of these. */
        private val ANSWERING = setOf("tell", "reply", "respond", "answer", "text", "message", "let", "ask", "send", "write", "say", "inform")

        /** Who a message is from may follow one of these, as in "what did Tom say" and "read Tom's message". */
        private val BEFORE_A_NAME =
            setOf("did", "does", "do", "has", "have", "is", "was", "are", "were", "from", "by", "read", "check", "show", "hear", "if", "what", "whats") +
                setOf("message", "messages", "text", "texts", "notification", "notifications")

        private val SKIPPED = setOf("the", "a", "an", "my", "me", "to", "back", "please", "out", "loud", "aloud", "on", "in", "just", "also")

        /** Words that can stand where a name would, and aren't one. */
        private val NOBODY =
            BEFORE_A_NAME + SAYING + LAST + THEM +
                setOf("i", "im", "we", "you", "it", "its", "he", "she", "they", "this", "these", "those", "one", "ones", "there", "here", "who", "someone") +
                setOf("somebody", "anyone", "anybody", "anything", "something", "everything", "all", "any", "some", "new", "recent", "unread", "important") +
                setOf("up", "going", "happening", "happened", "waiting", "missed", "miss", "come", "came", "comes", "arrived", "been", "got", "get", "said") +
                setOf("says", "sent", "wrote", "written", "texted", "messaged", "about", "and", "for", "of", "again", "now", "today", "yet", "tonight", "which") +
                setOf("where", "when", "how", "not", "yes", "no", "ok", "okay", "sure", "thanks", "thank", "sorry", "great", "good", "more", "most")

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
