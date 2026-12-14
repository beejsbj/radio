package dev.burooj.cockpitradio.botchat

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.BotChatEvent
import dev.burooj.cockpitradio.backend.BotChatMessage
import dev.burooj.cockpitradio.backend.Sender
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.store.Drain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** One line of a Bot Chat as the screen shows it. */
data class BotChatLine(
    val id: String,
    val sender: Sender,
    val text: String,
    val createdAt: String,
    val delivery: Delivery = Delivery.Stored,
) {
    sealed interface Delivery {
        /** In the session. */
        data object Stored : Delivery

        /** Burooj's, queued and not yet taken by the backend. */
        data object Sending : Delivery

        /** Burooj's, refused for good: [reason], in the backend's words. */
        data class NotSent(val reason: String) : Delivery

        /** Burooj's, passed to the busy session's owner, which didn't confirm it: it may have arrived. No retry. */
        data object Forwarded : Delivery
    }
}

data class BotChatState(
    val lines: List<BotChatLine> = emptyList(),
    val working: Boolean = false,
    val loading: Boolean = true,
    val connected: Boolean = false,
    /** Why there is nothing to show: the bot has no Bot Chat, or this phone's key was refused. */
    val problem: String? = null,
)

/**
 * One bot's Bot Chat while its screen is open (T-268): it follows the stream, reads history when the stream
 * opens (the contract's order, so nothing stored between the two is missed), and shows Burooj's sends from the
 * outbox until the session's copy arrives. Nothing of what is said is logged.
 *
 * What the outbox records decides how a send shows, never whether it is on the page: queued is Sending, refused
 * is Not sent, forwarded is its own honest line. One the backend took shows as stored, and only if it was sent from
 * this screen and no history read since; a session read after it was taken is the session's word on it, so a send
 * taken before the screen opened is never shown from the outbox, wherever it sits in the session.
 *
 * [run] runs its parts on the caller's dispatcher (the screen's main thread), so they share its state without locks.
 * shortcut: nothing of a Bot Chat is cached on the phone, so it shows only once the backend answers, and only the
 * newest page (50 messages); upgrade with a cache and paging back if Burooj wants to read it offline or further.
 */
class BotChatModel(
    private val botId: String,
    private val backend: Backend,
    private val sends: BotChatSends,
    private val outbox: BotChatOutbox,
    /** Asks the system to deliver what is queued once the screen is gone. */
    private val schedule: () -> Unit = {},
    private val newId: () -> String = { "bc-" + UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(BotChatState())
    val state: StateFlow<BotChatState> = _state.asStateFlow()

    private val stored = LinkedHashMap<String, BotChatMessage>()
    private var logId: String? = null
    private var outgoing: List<BotChatSend> = emptyList()
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    /** Sends made or retried from this screen and not yet superseded by a history read after the backend took them. */
    private val sentHere = mutableSetOf<String>()

    /** Runs until cancelled (the screen goes away): follows the Bot Chat and delivers what Burooj sends. */
    suspend fun run() = coroutineScope {
        launch { sends.sends(botId).collect { outgoing = it; publish() } }
        launch { deliver() }
        follow()
    }

    fun send(text: String, scope: CoroutineScope) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val id = newId()
        sentHere += id
        scope.launch {
            // Queued and handed to the system together, even if the screen closes now (T-268): the worker sends it.
            withContext(NonCancellable) {
                sends.queue(botId, id, trimmed)
                schedule()
            }
            kicks.trySend(Unit)
        }
    }

    fun retry(id: String, scope: CoroutineScope) {
        sentHere += id
        scope.launch {
            withContext(NonCancellable) {
                sends.retry(botId, id)
                schedule()
            }
            kicks.trySend(Unit)
        }
    }

    private suspend fun deliver() {
        var wait = FIRST_RETRY_MS
        while (true) {
            if (outbox.drain(botId) is Drain.WillRetry) {
                schedule()
                withTimeoutOrNull(wait) { kicks.receive() }
                wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
            } else {
                wait = FIRST_RETRY_MS
                kicks.receive()
            }
        }
    }

    private suspend fun follow() {
        // The stream's epoch and the last event seen in it; with no event seen there is no cursor, so no `after`.
        var epoch: String? = null
        var seen = 0L
        fun cursor() = if (seen > 0) StreamCursor(epoch, seen) else null
        var wait = FIRST_RETRY_MS
        // Told to resync: the next stream opens from nothing, and its history read starts afresh.
        var afresh = false
        var resyncedLast = false
        while (true) {
            var endedOnResync = false
            try {
                backend.botChatEvents(botId, cursor()).collect { event ->
                    when (event) {
                        is BotChatEvent.Opened -> {
                            epoch = event.epoch
                            seen = event.seq
                            _state.update { it.copy(connected = true) }
                            wait = FIRST_RETRY_MS
                            resyncedLast = false
                            // Opened, then read: what was stored before the stream opened comes from history.
                            loadNewest(fresh = event.restarted || afresh)
                            afresh = false
                        }
                        is BotChatEvent.Message -> {
                            seen = event.seq
                            if (event.logId != null && logId != null && event.logId != logId) {
                                // Hermes Agent replaced the Bot Chat: a new conversation, read afresh.
                                loadNewest(fresh = true)
                            } else {
                                stored[event.message.messageId] = event.message
                                publish()
                            }
                        }
                        is BotChatEvent.Working -> {
                            seen = event.seq
                            _state.update { it.copy(working = event.working) }
                        }
                        is BotChatEvent.Other -> seen = event.seq
                        is BotChatEvent.Resync -> {
                            // The backend can't replay what this stream missed: forget the cursor, and read
                            // history afresh once the next stream opens.
                            epoch = null
                            seen = 0
                            afresh = true
                            endedOnResync = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException) {
                if (!e.retryable) {
                    _state.update { it.copy(loading = false, connected = false, problem = e.message) }
                    return
                }
            } catch (e: Exception) {
                // A broken connection the client didn't wrap: reconnect from the cursor.
            }
            _state.update { it.copy(connected = false) }
            // A resync is the backend's answer, not a failure: reconnect at once, but only once in a row, so a
            // stream that resyncs again before it opens backs off as any failure does.
            if (endedOnResync && !resyncedLast) {
                resyncedLast = true
                continue
            }
            resyncedLast = endedOnResync
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private suspend fun loadNewest(fresh: Boolean) {
        // Taken before this read: the session now speaks for it, here or not.
        val taken = outgoing.filter { it.state == BotChatSend.State.SENT }.map { it.id }.toSet()
        val page = backend.botChatHistory(botId)
        sentHere -= taken
        if (fresh || (logId != null && page.logId != logId)) stored.clear()
        logId = page.logId
        page.messages.forEach { stored[it.messageId] = it }
        _state.update { it.copy(loading = false, problem = null) }
        publish()
    }

    private fun publish() {
        val inSession = stored.values.sortedWith(compareBy(nullsLast()) { it.position }).map {
            BotChatLine(it.messageId, it.sender, it.text, it.createdAt)
        }
        val seen = stored.keys
        // A forwarded one is stored under the owner's own id: the same words from Burooj in the session replace it.
        // shortcut: matched by text alone, so an older message of the same words hides it too; upgrade when the
        // contract tells Radio the id the owner stored it under.
        val burooj = stored.values.filter { it.sender == Sender.Burooj }.map { it.text }.toSet()
        val mine = outgoing.filter { it.id !in seen }.mapNotNull { send ->
            val delivery = when (send.state) {
                BotChatSend.State.QUEUED -> BotChatLine.Delivery.Sending
                BotChatSend.State.NOT_SENT -> BotChatLine.Delivery.NotSent(send.notSentReason ?: "Not sent.")
                BotChatSend.State.FORWARDED -> BotChatLine.Delivery.Forwarded.takeIf { send.text !in burooj }
                BotChatSend.State.SENT -> BotChatLine.Delivery.Stored.takeIf { send.id in sentHere }
            } ?: return@mapNotNull null
            BotChatLine(send.id, Sender.Burooj, send.text, send.queuedAt, delivery)
        }
        _state.update { it.copy(lines = inSession + mine) }
    }

    private companion object {
        const val FIRST_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
    }
}
