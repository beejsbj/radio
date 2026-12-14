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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

        /** Burooj's, on its way (or taken, and its session copy not here yet). */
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

    /** Runs until cancelled (the screen goes away): follows the Bot Chat and delivers what Burooj sends. */
    suspend fun run() = coroutineScope {
        launch { sends.sends(botId).collect { outgoing = it; publish() } }
        launch { deliver() }
        follow()
    }

    fun send(text: String, scope: CoroutineScope) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            sends.queue(botId, newId(), trimmed)
            kicks.trySend(Unit)
        }
    }

    fun retry(id: String, scope: CoroutineScope) {
        scope.launch {
            sends.retry(botId, id)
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
        var cursor: StreamCursor? = null
        var wait = FIRST_RETRY_MS
        // Told to resync: the next stream opens from nothing, and its history read starts afresh.
        var afresh = false
        while (true) {
            var endedOnResync = false
            try {
                backend.botChatEvents(botId, cursor).collect { event ->
                    when (event) {
                        is BotChatEvent.Opened -> {
                            cursor = StreamCursor(event.epoch, event.seq)
                            _state.update { it.copy(connected = true) }
                            wait = FIRST_RETRY_MS
                            // Opened, then read: what was stored before the stream opened comes from history.
                            loadNewest(fresh = event.restarted || afresh)
                            afresh = false
                        }
                        is BotChatEvent.Message -> {
                            cursor = cursor?.copy(seq = event.seq)
                            if (event.logId != null && logId != null && event.logId != logId) {
                                // Hermes Agent replaced the Bot Chat: a new conversation, read afresh.
                                loadNewest(fresh = true)
                            } else {
                                stored[event.message.messageId] = event.message
                                publish()
                            }
                        }
                        is BotChatEvent.Working -> {
                            cursor = cursor?.copy(seq = event.seq)
                            _state.update { it.copy(working = event.working) }
                        }
                        is BotChatEvent.Other -> cursor = cursor?.copy(seq = event.seq)
                        is BotChatEvent.Resync -> {
                            // The backend can't replay what this stream missed: forget the cursor, and read
                            // history afresh once the next stream opens.
                            cursor = null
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
            // A resync is the backend's answer, not a failure: reconnect at once (once; a failing reconnect
            // backs off as usual).
            if (endedOnResync) continue
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private suspend fun loadNewest(fresh: Boolean) {
        val page = backend.botChatHistory(botId)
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
        val mine = outgoing.filter { it.id !in seen }.map { send ->
            BotChatLine(
                send.id, Sender.Burooj, send.text, send.queuedAt,
                when (send.state) {
                    BotChatSend.State.NOT_SENT -> BotChatLine.Delivery.NotSent(send.notSentReason ?: "Not sent.")
                    else -> BotChatLine.Delivery.Sending
                },
            )
        }
        _state.update { it.copy(lines = inSession + mine) }
    }

    private companion object {
        const val FIRST_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
    }
}
