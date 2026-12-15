package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A backend that keeps contract v0 using recorded fixtures (contract/fixtures/v0, written by the
 * cockpit plugin's tests): the bot list, one recorded stream, and the history pages. It goes
 * through the same [ContractCodec] and [SseParser] as [HermesBackend], so a fixture the app can't
 * read fails here first.
 *
 * It also behaves like the plugin where the app depends on it:
 *  - every message that reaches a bot is logged, and [history] pages that log newest-first the way
 *    the plugin does;
 *  - sending the same `clientMessageId` and text again is answered like the first time and does
 *    not reach the bot again; other text under the same id is a 409;
 *  - [events] first says the stream is open, then replays what the backend holds after the cursor
 *    (from the start when the cursor's epoch isn't [epoch]), and (with [stayOpen]) follows live events.
 *
 * Tests drive it: [reachable] is airplane mode, [dropNextResponse] is a 202 lost on the way back,
 * [publish], [userEcho] and [botSays] are the bot side, [dropConnection] ends the live stream.
 */
class FakeBackend(
    private val botsJson: String,
    private val recordedStream: String?,
    historyFixtures: List<String> = emptyList(),
    /** Keep each [events] flow open after the replay, delivering what is published next. */
    private val stayOpen: Boolean = false,
    epoch: String = "fixture",
) : Backend {
    /** The backend's run id; [restart] gives it a new one. */
    private var epoch: String = epoch

    /** The id of the history log (T-229): the plugin's, from the fixtures, until [recreateLog] makes a new one. */
    private var logId: String? = historyFixtures.firstNotNullOfOrNull { ContractCodec.decodeHistory(it).logId }

    /** Call turns handed over with [sendVoiceTurn]: (bot, transcript, client message id). */
    val voiceTurns = CopyOnWriteArrayList<Triple<String, String, String>>()

    /** Turns asked to stop with [stopTurn], in order: (bot, turn id). */
    val turnStops = CopyOnWriteArrayList<Pair<String, String>>()

    /** The cursor each [events] call asked to resume from, in order: what a reconnect really sent. */
    val streamRequests = mutableListOf<StreamCursor?>()

    /** False plays airplane mode: every call fails as unreachable. */
    @Volatile var reachable = true

    /** The next accepted send reaches the bot, but its answer is lost: the caller sees a network failure. */
    @Volatile var dropNextResponse = false

    /** The next send is refused with this (a permanent refusal such as a 413, or a 503), then it clears. */
    @Volatile var failNextSend: BackendException? = null

    /** The push endpoint last registered, or null (T-221). */
    @Volatile var pushEndpoint: String? = null
        private set

    /** Faces by bot id, for tests that draw notifications. */
    val faces = mutableMapOf<String, ByteArray>()

    /** Refuses the next push registration with this, as the plugin does for an address it won't publish to. */
    @Volatile var failNextPush: BackendException? = null

    /** The keys last registered with [pushEndpoint]. */
    @Volatile var pushKeys: Pair<String, String>? = null
        private set

    /** Runs inside a registration, after it was accepted and before it returns (to change things mid-flight). */
    @Volatile var duringRegisterPush: (() -> Unit)? = null

    /** How many push registrations were accepted. */
    @Volatile var registrations = 0
        private set

    /** How many times a push registration was removed. */
    @Volatile var unregistered = 0
        private set

    override suspend fun registerPush(endpoint: String, p256dh: String, auth: String) {
        online()
        failNextPush?.let { failNextPush = null; throw it }
        pushEndpoint = endpoint
        pushKeys = p256dh to auth
        registrations++
        duringRegisterPush?.invoke()
    }

    /** Feedback records the intake kept (T-214), each once by its record id, in arrival order. */
    val feedback = mutableListOf<FeedbackRecord>()

    override suspend fun sendFeedback(record: FeedbackRecord) {
        online()
        synchronized(feedback) { if (feedback.none { it.recordId == record.recordId }) feedback += record }
    }

    override suspend fun unregisterPush() {
        online()
        failNextPush?.let { failNextPush = null; throw it }
        unregistered++
        pushKeys = null
        pushEndpoint = null
    }

    override suspend fun face(botId: String): ByteArray? {
        online()
        return faces[botId]
    }

    /** Every call made on the backend, whether or not it was served. */
    var requests = 0
        private set

    /** What the bots actually received, in order: the proof of "delivered once". */
    data class Delivered(val botId: String, val clientMessageId: String, val text: String, val kind: String = ContractCodec.TEXT)
    val delivered = mutableListOf<Delivered>()

    /** Older shape kept for the walking-skeleton tests: (bot, text, client message id). */
    val sent: List<Triple<String, String, String>> get() = delivered.map { Triple(it.botId, it.text, it.clientMessageId) }

    private class Stored(val botId: String, var message: HistoryMessage)

    private val log = mutableListOf<Stored>()
    private val replay = mutableListOf<ConversationEvent>()
    private val live = MutableSharedFlow<ConversationEvent>(extraBufferCapacity = 1024)
    /** Wait for a live subscription (past replay), or for the collector to finish handling a turn start. */
    internal val liveSubscriptions = AtomicInteger()
    @Volatile internal var lastDeliveredStartId: String? = null
        private set
    private var seq = 100L
    private var clock = 0
    private var positions = 0L

    init {
        historyFixtures.map { ContractCodec.decodeHistory(it) }
            .flatMap { page -> page.messages.map { page.botId to it } }
            .distinctBy { (_, m) -> m.position }
            .sortedBy { (_, m) -> m.position }
            .forEach { (bot, m) -> log += Stored(bot, m); positions = maxOf(positions, m.position) }
    }

    private fun online() {
        requests++
        if (!reachable) throw BackendException.Unreachable(IOException("no signal"))
    }

    override suspend fun listBots(): List<Bot> {
        online()
        return ContractCodec.decodeBots(botsJson)
    }

    override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
        receive(botId, text, clientMessageId, ContractCodec.TEXT)

    /** A voice message (T-224): kept as its own kind in the echo and the log, as the plugin does. */
    override suspend fun sendVoiceMessage(botId: String, transcript: String, clientMessageId: String): SendReceipt =
        receive(botId, transcript, clientMessageId, ContractCodec.VOICE_MESSAGE)

    private fun receive(botId: String, text: String, clientMessageId: String, kind: String): SendReceipt {
        online()
        failNextSend?.let { failNextSend = null; throw it }
        if (ContractCodec.decodeBots(botsJson).none { it.id == botId }) throw BackendException.UnknownBot(botId)
        val earlier = delivered.firstOrNull { it.botId == botId && it.clientMessageId == clientMessageId }
        if (earlier != null && earlier.text != text) {
            throw BackendException.Http(409, "client_message_id was already used for a different message.")
        }
        if (earlier == null) {
            delivered += Delivered(botId, clientMessageId, text, kind)
            userEcho(botId, clientMessageId, text, kind)
        }
        if (dropNextResponse) {
            dropNextResponse = false
            throw BackendException.Unreachable(IOException("the answer was lost"))
        }
        return SendReceipt(botId, clientMessageId, clientMessageId)
    }

    override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
        val receipt = sendText(botId, transcript, clientMessageId)
        voiceTurns += Triple(botId, transcript, clientMessageId)
        return receipt
    }

    override suspend fun stopTurn(botId: String, turnId: String): TurnStop {
        online()
        turnStops += botId to turnId
        return TurnStop.Stopping
    }

    override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
        online()
        streamRequests += after
        val restarted = after != null && after.seq > 0 && after.epoch != epoch
        val from = if (restarted) 0 else after?.seq
        emit(ConversationEvent.StreamOpened(from ?: 0, botId, epoch, restarted))
        // The recorded stream (seq 1..9) plus anything published since, as the plugin's replay buffer would hold.
        val recorded = recordedStream?.let { SseParser.parseAll(it).map { frame -> ContractCodec.decodeEvent(frame.data) } }.orEmpty()
        val held = recorded + replay
        held.filter { it.botId == botId && (from == null || it.seq > from) }.forEach { emit(it) }
        if (stayOpen) {
            // The drop marker names no bot, so it is recognised before the bot filter (the other way
            // round it never reached the stream, and no test ever reconnected).
            live.onSubscription { liveSubscriptions.incrementAndGet() }
                .takeWhile { !(it is ConversationEvent.Unknown && it.type == CONNECTION_DROPPED) }
                .filter { it.botId == botId }
                .collect {
                    emit(it)
                    if (it is ConversationEvent.TurnStarted) lastDeliveredStartId = it.turnId
                }
        }
    }

    /** Approval and question cards the bots are waiting on, by id: what they offer, and the answer once given. */
    private class Card(
        val botId: String, val approval: Boolean, val choices: List<String>, val multi: Boolean = false,
        var answer: String? = null, var open: Boolean = true,
    )
    private val cards = mutableMapOf<String, Card>()

    /** Cards whose answers Hermes Agent's gate refuses from Radio (the plugin's 403): they stay waiting. */
    private val refusing = mutableSetOf<String>()

    /** From now on, answers to card [cardId] are refused, as Hermes Agent's gate refuses an actor it doesn't allow. */
    fun refuseAnswers(cardId: String) {
        refusing += cardId
    }

    /** Every answer a bot's run actually received: (bot, card id, answer). The proof a tap went through. */
    val answers = mutableListOf<Triple<String, String, String>>()

    override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = answer(botId, approvalId, choice, approval = true)

    override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = answer(botId, questionId, answer, approval = false)

    override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) =
        answer(botId, questionId, answers.joinToString(", "), approval = false, several = answers)

    /**
     * The plugin's rules: an unknown card is a 404, an answer the card doesn't take is a 400 (a
     * multi-select question takes [several] of its choices, any other card one), a refused one a 403,
     * a repeat of the same answer is fine, and another answer to a closed card is a 409. The bot's
     * run gets a multi-select answer as a JSON array of the chosen labels.
     */
    private fun answer(botId: String, id: String, value: String, approval: Boolean, several: List<String>? = null) {
        online()
        val card = cards[id]?.takeIf { it.botId == botId && it.approval == approval }
            ?: throw BackendException.Http(404, "No card $id is waiting here.")
        if (card.multi != (several != null)) throw BackendException.Http(400, "Not an answer this card takes.")
        val chosen = several ?: listOf(value)
        if (chosen.isEmpty() || (card.choices.isNotEmpty() && chosen.any { it !in card.choices })) {
            throw BackendException.Http(400, "Not an offered answer.")
        }
        val received = several?.let { list -> JsonArray(list.map { JsonPrimitive(it) }).toString() } ?: value
        if (!card.open) {
            if (card.answer == received) return
            throw BackendException.Http(409, "That card was already answered, or it has expired.")
        }
        if (id in refusing) throw BackendException.NotPermitted("Hermes Agent doesn't take answers to this card from Radio. It is still waiting.")
        card.open = false
        card.answer = received
        answers += Triple(botId, id, received)
        val event = if (approval) ConversationEvent.ApprovalResolved(++seq, botId, id, value, "answered", nextAt())
        else ConversationEvent.QuestionAnswered(++seq, botId, id, value, "answered", nextAt(), answers = several)
        if (dropNextResponse) {
            dropNextResponse = false
            publish(event)
            throw BackendException.Unreachable(IOException("the answer was lost"))
        }
        publish(event)
    }

    /** The bot's run asks Burooj to approve [command]; it waits until a card answers. */
    fun approvalRequested(botId: String, approvalId: String, command: String, turnId: String = "t1") = publish(
        ConversationEvent.ApprovalRequested(
            ++seq, botId, approvalId, turnId, "Run this?\n```\n$command\n```", command, "recursive delete",
            listOf(CardChoice("once", "Allow once", "primary"), CardChoice("deny", "Deny", "danger")), nextAt(),
        ),
    )

    /** The approval timed out with nobody answering it. */
    fun approvalExpired(botId: String, approvalId: String) {
        cards[approvalId]?.open = false
        publish(ConversationEvent.ApprovalResolved(++seq, botId, approvalId, null, "expired", nextAt()))
    }

    /** Someone answered the approval somewhere else (in Telegram, say); the stream doesn't say with what. */
    fun approvalAnsweredElsewhere(botId: String, approvalId: String) {
        cards[approvalId]?.open = false
        publish(ConversationEvent.ApprovalResolved(++seq, botId, approvalId, null, "answered", nextAt()))
    }

    /** The bot's run asks Burooj [text], offering [choices] (several at once when [multiSelect]). */
    fun questionAsked(botId: String, questionId: String, text: String, choices: List<String>, multiSelect: Boolean = false, turnId: String = "t1") =
        publish(ConversationEvent.QuestionAsked(++seq, botId, questionId, turnId, text, choices, multiSelect, nextAt()))

    override suspend fun history(botId: String, before: Long?, limit: Int): HistoryPage {
        online()
        val mine = log.filter { it.botId == botId }.map { it.message }.sortedBy { it.position }
        val older = mine.filter { before == null || it.position < before }
        val page = older.takeLast(limit.coerceIn(1, 100))
        val more = older.size > page.size
        return HistoryPage(botId, page, if (more) page.first().position else null, logId)
    }

    /**
     * The history file is made afresh (deleted, or restored from elsewhere): it is empty, numbering
     * starts over, and it has a new id. The stream's epoch is a separate thing and does not change.
     */
    fun recreateLog(newLogId: String) {
        log.clear()
        positions = 0
        logId = newLogId
    }

    // The bot side, for tests ---------------------------------------------------------------------

    private fun nextAt() = "2026-12-13T09:00:00.%03dZ".format(++clock)

    /** The echo of Burooj's message, as the plugin publishes it when the bot receives one. */
    fun userEcho(botId: String, messageId: String, text: String, kind: String = ContractCodec.TEXT) = publish(
        ConversationEvent.UserMessage(++seq, botId, messageId, messageId, text, nextAt(), kind),
    )

    /** A bot message as it grows ([complete] false) and when it is final. */
    fun botSays(
        botId: String, messageId: String, text: String, complete: Boolean = true, turnId: String = "t1",
        kind: String = ContractCodec.TEXT,
    ) = publish(
        ConversationEvent.BotText(++seq, botId, messageId, turnId, text, complete, nextAt(), kind),
    )

    /** The bot started working on Burooj's message [clientMessageId]. */
    fun turnStarted(botId: String, turnId: String = "t1", clientMessageId: String? = null) = publish(
        ConversationEvent.TurnStarted(++seq, botId, turnId, clientMessageId, nextAt()),
    )

    /** The bot finished (or failed, or was cancelled in) turn [turnId]. */
    fun turnCompleted(botId: String, turnId: String = "t1", outcome: String = "success") = publish(
        ConversationEvent.TurnCompleted(++seq, botId, turnId, outcome, nextAt()),
    )

    /** The backend process restarts: a new epoch, its numbering and replay buffer start again (the
     *  history log is kept, as the plugin's is), and every open stream ends. */
    fun restart(newEpoch: String) {
        epoch = newEpoch
        replay.clear()
        seq = 0
        dropConnection()
    }

    /** Log [event] the way the plugin does, hold it for replay, and deliver it to open streams. */
    fun publish(event: ConversationEvent) {
        when (event) {
            is ConversationEvent.UserMessage -> if (log.none { it.botId == event.botId && it.message.messageId == event.messageId }) {
                log += Stored(event.botId, HistoryMessage(++positions, event.messageId, true, event.text, true, event.at, event.kind))
            }
            is ConversationEvent.BotText -> {
                val stored = log.firstOrNull { it.botId == event.botId && it.message.messageId == event.messageId }
                if (stored == null) {
                    log += Stored(event.botId, HistoryMessage(++positions, event.messageId, false, event.text, event.complete, event.at, event.kind))
                } else if (!stored.message.complete) {
                    stored.message = stored.message.copy(text = event.text, complete = event.complete)
                }
            }
            is ConversationEvent.MessageDeleted -> log.removeAll { it.botId == event.botId && it.message.messageId == event.messageId }
            is ConversationEvent.ApprovalRequested -> cards.getOrPut(event.approvalId) {
                Card(event.botId, approval = true, choices = event.choices.map { it.choice })
            }
            is ConversationEvent.QuestionAsked -> cards.getOrPut(event.questionId) {
                Card(event.botId, approval = false, choices = event.choices, multi = event.multiSelect)
            }
            else -> Unit
        }
        replay += event
        live.tryEmit(event)
    }

    /** Ends every open live stream, as a dropped connection does. */
    fun dropConnection() {
        live.tryEmit(ConversationEvent.Unknown(0, "", CONNECTION_DROPPED))
    }

    companion object {
        private const val CONNECTION_DROPPED = "__connection_dropped"

        /** Loads the fixtures from the classpath (they are test resources). */
        fun fromFixtures(
            stream: String = "stream-otto-reply.sse",
            loader: ClassLoader = FakeBackend::class.java.classLoader!!,
            stayOpen: Boolean = false,
            withRecordedStream: Boolean = true,
        ): FakeBackend {
            fun read(name: String) = loader.getResourceAsStream("v0/$name")!!.bufferedReader().readText()
            return FakeBackend(
                botsJson = read("bots.json"),
                recordedStream = if (withRecordedStream) read(stream) else null,
                historyFixtures = listOf(read("history-oldest-page.json"), read("history-newest-page.json")),
                stayOpen = stayOpen,
            )
        }
    }
}
