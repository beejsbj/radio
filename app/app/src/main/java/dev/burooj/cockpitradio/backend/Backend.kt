package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The system that hosts the bots and their conversations (glossary: Backend).
 *
 * Implementations: [HermesBackend] (Hermes Agent through the cockpit plugin, contract v0),
 * [FakeBackend] (fixtures recorded from the plugin's tests), and later Threebot.
 *
 * Contract v0 covers what this interface declares today: the bot list, sending text, voice turns,
 * one bot's live event stream, and its history pages (the conversation store syncs from them). The
 * spec's later needs arrive as further contract versions and land here as new members, in roughly
 * this order:
 *  - voice messages (transcript only);
 *  - memory summaries; appending a call transcript without running a turn;
 *  - the live-voice credential and read tools.
 * The judge's addressing question arrived with T-215 ([judgeAddressed]), the feedback intake with
 * T-214 ([sendFeedback]).
 */
interface Backend {
    /** Every bot the backend serves, in display order. */
    suspend fun listBots(): List<Bot>

    /**
     * Hand [text] to [botId]'s conversation. Everything the bot does next arrives on [events].
     * [clientMessageId] is chosen by the app so the echo on the stream can be matched to the
     * message it already shows. It is also an idempotency key: sending the same id and text again
     * is answered like the first time and does not reach the bot twice, so a caller that never
     * saw the answer may retry safely. The same id with other text fails with [BackendException.Http] 409.
     */
    suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt

    /**
     * Hand [text] and [attachments] to [botId]'s conversation as one message (T-223), with the same
     * [clientMessageId] rules as [sendText]: a repeat of the same id, text and files is answered as the
     * first was and reaches the bot once. [text] may be empty when there is an attachment. A file the
     * backend refuses for good (too large, a type it doesn't take) fails with [BackendException.Http]
     * 413 or 415, which retrying won't fix.
     */
    suspend fun sendMessage(botId: String, text: String, clientMessageId: String, attachments: List<OutgoingAttachment>): SendReceipt =
        if (attachments.isEmpty()) sendText(botId, text, clientMessageId)
        else throw BackendException.Http(501, "This backend can't take attachments.")

    /** The bytes of attachment [attachmentId] of [botId]'s conversation, or null when the backend no longer keeps it. */
    suspend fun attachment(botId: String, attachmentId: String): ByteArray? = null

    /**
     * Hand one of Burooj's call turns to [botId] as a voice turn: the [transcript] recognised on
     * the phone, never audio. The bot treats it as spoken (on Hermes Agent, a voice message), so
     * its reply is phrased to be heard. Replies arrive on [events] like any other.
     * Send the request only once. A lost receipt or a 503 can follow delivery (T-382).
     */
    suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt

    /** A saved correction can lose its evidence on the worker queue. Null means no POST. */
    suspend fun sendCorrection(botId: String, transcript: String, clientMessageId: String, admit: suspend () -> Boolean): SendReceipt? =
        if (admit()) sendVoiceTurn(botId, transcript, clientMessageId) else null

    /** A Live hand-off is a voice turn whose POST must not be replayed on an ambiguous failure. */
    suspend fun sendHandOff(botId: String, transcript: String, clientMessageId: String): SendReceipt =
        sendVoiceTurn(botId, transcript, clientMessageId)

    /**
     * Hand [transcript], a message Burooj recorded outside a call, to [botId] (T-224): the words the phone
     * recognised, never audio, with the same [clientMessageId] and idempotency rules as [sendText]. The bot
     * treats it as spoken and its reply comes back as a voice reply ([HistoryMessage.kind], [ConversationEvent.BotText.kind]).
     * A backend that has no voice messages refuses it, and the message is marked not sent.
     */
    suspend fun sendVoiceMessage(botId: String, transcript: String, clientMessageId: String): SendReceipt =
        throw BackendException.Http(501, "This backend can't take voice messages.")

    /**
     * [botId]'s live events. With [after] the stream first replays what the backend still holds
     * after that cursor; null means live events only. The first item is always
     * [ConversationEvent.StreamOpened], sent as soon as the backend accepts the stream. When the
     * backend has restarted since [after]'s epoch, the stream replays from the start of the new
     * epoch and says so. The flow ends when the connection does, and cancelling its collector
     * closes the connection at once; callers reconnect from the cursor they hold.
     */
    fun events(botId: String, after: StreamCursor? = null): Flow<ConversationEvent>

    /**
     * One page of [botId]'s conversation as the backend has stored it: the newest [limit] messages
     * older than position [before] (the newest of all when null), oldest first.
     */
    suspend fun history(botId: String, before: Long? = null, limit: Int = 50): HistoryPage

    /**
     * Answer [botId]'s approval card [approvalId] with [choice] (one the card offered). Repeating the
     * same answer is harmless. A card that already closed (answered otherwise, expired, or from before
     * the backend restarted) fails with [BackendException.Http] 409 or 404, which retrying won't fix.
     */
    suspend fun answerApproval(botId: String, approvalId: String, choice: String)

    /** Answer [botId]'s question card [questionId] with [answer], like [answerApproval]. */
    suspend fun answerQuestion(botId: String, questionId: String, answer: String)

    /**
     * Answer [botId]'s multi-select question [questionId] with several of its choices at once, like
     * [answerApproval]. Hermes Agent's gate may refuse who is answering, on any card:
     * [BackendException.NotPermitted], with the card still waiting for an answer given elsewhere.
     */
    suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>)

    /**
     * Stop [turnId], one running turn of [botId] (T-301), and nothing else: the bot's subagents, background
     * processes and queued messages go on, and no message is added. [turnId] is the id from the turn's
     * [ConversationEvent.TurnStarted]. Answers [TurnStop.Stopping] when the running turn was signalled (it
     * ends at its next check, and the stream still ends it with a TurnCompleted) and [TurnStop.AlreadyFinished]
     * when it had ended: a no-op. An id the backend never ran is [BackendException.Http] 404 and a turn it
     * could not signal is 503 (nothing was stopped); both are for the caller to ignore or log, never to retry
     * for ever. A backend that cannot stop a turn says 501.
     */
    suspend fun stopTurn(botId: String, turnId: String): TurnStop =
        throw BackendException.Http(501, "This backend can't stop a turn.")

    /**
     * Tell the backend where to push this device's new replies: [endpoint] is the UnifiedPush
     * address the ntfy app made for Radio, and [p256dh] and [auth] are the public key and auth secret
     * the UnifiedPush connector made for it (base64url): the backend encrypts every push to them
     * (RFC 8291), so nothing between it and the phone can read a reply. The backend keeps one
     * registration per device, so a second call replaces the first. A backend that publishes no
     * pushes ignores it.
     */
    suspend fun registerPush(endpoint: String, p256dh: String, auth: String) {}

    /** Stop pushes to this device. */
    suspend fun unregisterPush() {}

    /** [botId]'s face as an image, or null when it has none. */
    suspend fun face(botId: String): ByteArray? = null

    /**
     * The judge (T-215): was [transcript], said on a call with [currentBotId], meant for a bot, and
     * which bot did Burooj speak to by name? Fails with [BackendException.NoJudge] when the backend
     * has no judge to ask (its chain is off, the default, or every provider in it failed), and the
     * caller then uses the phone's own rules. A backend without a judge says so.
     */
    suspend fun judgeAddressed(transcript: String, currentBotId: String): Addressing =
        throw BackendException.NoJudge("This backend has no judge.")

    /**
     * Keep [record] in the backend's feedback intake (T-214): a tap after a call, the spoken marker,
     * or a call's timings. Never audio. Sending the same record again is harmless (its record id). A
     * backend that keeps no feedback must report a refusal.
     */
    suspend fun sendFeedback(record: FeedbackRecord): Unit =
        throw BackendException.NotPermitted("Feedback unavailable")

    /** Online only. Never send words to a backend that has not acknowledged this exact marker and capability. */
    suspend fun attachFeedbackWords(marker: FeedbackRecord.Marker, onMarkerReceived: suspend () -> Unit = {}): Unit =
        throw BackendException.Http(404, "Words unavailable")

    /**
     * Live mode (T-225): a short-lived credential for one live call with [botId]. Fails with [LiveUnavailable]
     * when the backend has no live voice (off, the default) or its provider refused; the call is then direct.
     */
    suspend fun liveCredential(botId: String): LiveCredential = throw LiveUnavailable(LiveUnavailableReason.Off)

    /**
     * Live mode (T-225): an exchange with the live voice is kept in Radio's own conversation on the backend, never
     * a bot's (the live voice is Radio, the app). [exchangeId] makes a retry the same append. A backend without
     * live mode keeps nothing.
     */
    suspend fun keepLiveExchange(exchangeId: String, lines: List<LiveLine>) {}

    /**
     * Live mode (T-226): run the live voice's read tool [name] with [arguments] (JSON text, as the live voice gave
     * them) on the backend, and return its output as JSON text for the live voice. Read only: no tool changes
     * anything, and none starts a bot's run. A backend without live mode has no tools.
     */
    suspend fun liveTool(name: String, arguments: String): String = throw LiveUnavailable(LiveUnavailableReason.Off)

    /**
     * Live mode (T-226): what [botId]'s memory holds, read only and capped (`GET /bots/{bot}/summary`), for the live
     * voice when the call moves to that bot. Null when this backend keeps none. A backend without live mode has none.
     */
    suspend fun memorySummary(botId: String): String? = null

    /**
     * One page of [botId]'s Bot Chat (T-268), read from its Hermes Agent session: the newest [limit] messages
     * older than position [before], oldest first. Fails with [BackendException.NoBotChat] when the bot has none.
     */
    suspend fun botChatHistory(botId: String, before: Long? = null, limit: Int = 50): BotChatPage =
        throw BackendException.NoBotChat(botId)

    /**
     * [botId]'s Bot Chat as it changes, like [events]: [BotChatEvent.Opened] first, then each new message once,
     * with its sender. Open it, then read [botChatHistory]: nothing stored between the two is missed.
     */
    fun botChatEvents(botId: String, after: StreamCursor? = null): Flow<BotChatEvent> =
        flow { throw BackendException.NoBotChat(botId) }

    /**
     * Hand [text] to [botId]'s Bot Chat, with the same [clientMessageId] rules as [sendText]. A refusal for good
     * is [BackendException.Http] 422 (or 409), which is never retried; 503 is.
     */
    suspend fun sendBotChat(botId: String, text: String, clientMessageId: String): SendReceipt =
        throw BackendException.NoBotChat(botId)
}

/** What [Backend.stopTurn] did: signalled the running turn, or found it already over. */
enum class TurnStop { Stopping, AlreadyFinished }

/**
 * The judge's answer to "whom is Burooj speaking to?". [botId] is the bot he spoke to by name, or
 * null when he named none. [toABot] says whether the line was meant for a bot at all. [confidence]
 * is the answering [provider]'s own, on its own scale.
 */
data class Addressing(val toABot: Boolean, val botId: String?, val confidence: Double?, val provider: String)

/**
 * One page of history. [nextBefore] is the `before` that fetches the page after this one, or null at the start.
 * [logId] names the backend's log the positions belong to (T-229): positions only mean something inside one
 * log, so a different id than last time means numbering started over. Null from a backend that names none.
 */
data class HistoryPage(val botId: String, val messages: List<HistoryMessage>, val nextBefore: Long?, val logId: String? = null)

data class HistoryMessage(
    /** The message's place in the backend's log; only grows, so it can order and page. */
    val position: Long,
    val messageId: String,
    val fromBurooj: Boolean,
    val text: String,
    /** False while a bot message is still being written. */
    val complete: Boolean,
    val createdAt: String,
    /**
     * Burooj's message: `text`, `voice_turn` (one of his call turns) or `voice_message`. A bot's message:
     * `text`, or `voice_reply` when it answers a voice message (T-224).
     */
    val kind: String = ContractCodec.TEXT,
    /** What Burooj attached (T-223); empty for a bot's message and for a message without any. */
    val attachments: List<AttachmentInfo> = emptyList(),
)

/**
 * Where one bot's stream resumes: the backend's [epoch] (a new one each time it starts) and the last
 * [seq] seen in it. Sequence numbers count within an epoch, so the two travel together, per bot.
 */
data class StreamCursor(val epoch: String?, val seq: Long)

data class Bot(
    val id: String,
    val name: String,
    val description: String?,
    val color: String?,
    val faceUrl: String?,
    val isDefault: Boolean,
    /**
     * The bot's voice for each speech engine, by engine id (`"kokoro"` to `"af_bella"`, `"supertonic"`
     * to `"F3"`), as the backend delivers it. Empty when the backend names none: the app then speaks
     * the bot in the engine's default voice.
     */
    val voice: Map<String, String> = emptyMap(),
    /** Whether the bot has a Bot Chat (T-268): its Hermes Agent session where it can message other bots. */
    val botChat: Boolean = false,
)

data class SendReceipt(val botId: String, val clientMessageId: String, val messageId: String)

/** What can go wrong talking to a backend, in terms the screens can explain. */
sealed class BackendException(message: String) : Exception(message) {
    /**
     * Whether trying the same request again later can succeed. A send that fails this way stays
     * queued; one that fails the other way can never be delivered and is marked not sent.
     */
    abstract val retryable: Boolean

    // Neither is retried: asking again with the same key is refused again, so the message is marked
    // not sent, in plain words, and Burooj can try again once the key is sorted out (T-238 F6).
    class Unauthorized : BackendException("The backend no longer accepts this phone's key. It may have been revoked: ask for a new one.") { override val retryable = false }
    class NoKey : BackendException("Radio has no key for the backend yet.") { override val retryable = false }
    class UnknownBot(botId: String) : BackendException("No bot \"$botId\" on the backend.") { override val retryable = false }
    /** The bot has no Bot Chat, or this backend can't reach Bot Chats (T-268). Radio never makes one. */
    class NoBotChat(botId: String) : BackendException("\"$botId\" has no Bot Chat.") { override val retryable = false }
    class NotRouted(botId: String) : BackendException("\"$botId\" isn't routed for Radio yet.") { override val retryable = true }
    class Http(val status: Int, message: String) : BackendException(message) {
        override val retryable get() = status >= 500 || status == 408 || status == 429
    }
    /**
     * Hermes Agent's gate won't take this answer from Radio (the contract's 403 `not_permitted`). The
     * card is still open and the bot's run still waiting, for an answer given where it was asked.
     */
    class NotPermitted(message: String) : BackendException(message) { override val retryable = false }
    /** The backend has no judge to ask (T-215): its chain is off. The phone's rules decide instead;
     *  asking again won't help until the backend's config changes. A backend from before T-312 also
     *  says this when every provider failed. */
    class NoJudge(message: String) : BackendException(message) { override val retryable = false }
    /** The backend's judge chain is on, but every provider in it failed this time (T-312). The next
     *  line may get an answer. */
    class JudgeFailed(message: String) : BackendException(message) { override val retryable = true }
    class Unreachable(cause: Throwable) : BackendException("Can't reach the backend: ${cause.message}") { override val retryable = true }

    /**
     * An answer that arrived but can't be read: something between the app and the backend rewrote it
     * (a captive portal, a proxy's error page), or it was cut short. The request may or may not have
     * been handled. The outbox can retry with the same ID. In a call we keep listening
     * for a matching reply without posting the turn again.
     */
    class BadAnswer(cause: Throwable) : BackendException("The backend's answer could not be read: ${cause.message}") { override val retryable = true }
}
