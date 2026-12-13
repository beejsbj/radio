package dev.burooj.cockpitradio.conversation

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.push.VisibleConversation
import dev.burooj.cockpitradio.store.Conversation
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.ConversationSync
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxRunner
import dev.burooj.cockpitradio.store.OutboxScheduler
import dev.burooj.cockpitradio.store.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

sealed interface BotsState {
    data object Loading : BotsState
    data class Loaded(val bots: List<Bot>) : BotsState
    data class Failed(val reason: String) : BotsState
}

/**
 * What the screens talk to. Everything they show comes from [ConversationStore], the phone's own
 * copy, so a screen opens at once and never waits on the backend; [ConversationSync] and the
 * outbox keep that copy current behind it.
 */
class RadioViewModel(
    private val backend: Backend,
    private val store: ConversationStore,
    // Required: a default would make a second Outbox with its own lease, and the one-drain-at-a-time
    // guarantee would be gone. Pass RadioGraph's (T-238 F7).
    outbox: Outbox,
    private val scheduler: OutboxScheduler = OutboxScheduler.None,
) : ViewModel() {
    private val sync = ConversationSync(
        backend, store,
        // positions and counts only; unit tests on a plain JVM have no android.util.Log
        log = { line -> runCatching { Log.d("CockpitRadioSync", line) } },
    )
    private val runner = OutboxRunner(outbox)

    private val _bots = MutableStateFlow<BotsState>(BotsState.Loading)
    val bots: StateFlow<BotsState> = _bots.asStateFlow()

    /** Whether the open conversation is following the backend, and what's wrong if it isn't. */
    val status: StateFlow<SyncStatus> = sync.status

    private var syncJob: Job? = null
    private var syncBot: String? = null

    init {
        viewModelScope.launch { runner.run() }
        refreshBots()
    }

    /** Shows the bots stored from last time at once, then asks the backend for the current list. */
    fun refreshBots() {
        viewModelScope.launch {
            val stored = store.bots()
            if (stored.isNotEmpty()) _bots.value = BotsState.Loaded(stored)
            try {
                // The default bot first; the rest as the backend ordered them.
                val listed = backend.listBots().sortedByDescending { it.isDefault }
                store.saveBots(listed)
                _bots.value = BotsState.Loaded(listed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't refresh the bot list", e)
                if (stored.isEmpty()) _bots.value = BotsState.Failed(e.message ?: e.toString())
            }
        }
    }

    /** [botId]'s conversation from the phone's copy. Emits at once, then on every change. */
    fun conversation(botId: String): Flow<Conversation> = store.conversation(botId)

    /** Start following [botId] on the backend (and stop following any other). */
    fun open(botId: String) {
        if (syncBot == botId && syncJob?.isActive == true) return
        syncJob?.cancel()
        syncBot = botId
        // Burooj is looking at this conversation, so a reply to it needs no notification (T-221).
        VisibleConversation.botId = botId
        syncJob = viewModelScope.launch { sync.follow(botId) }
    }

    /**
     * Stop following [botId]; the screen calls this when it leaves or goes to the background. A
     * late call for a bot that is no longer the open one changes nothing.
     */
    fun close(botId: String) {
        if (syncBot != botId) return
        syncJob?.cancel()
        syncJob = null
        syncBot = null
        if (VisibleConversation.botId == botId) VisibleConversation.botId = null
    }

    /** Shows the message now, as pending, and delivers it as soon as the backend can be reached. */
    fun send(botId: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val clientMessageId = "c_" + UUID.randomUUID().toString().replace("-", "").take(16)
        viewModelScope.launch {
            // Stored and handed to the system together, even if the screen goes away between the
            // two: a message that is stored but never scheduled would wait for the next app open (T-238 F3).
            withContext(NonCancellable) {
                store.queueSend(botId, trimmed, clientMessageId)
                // The system delivers it even if Radio is closed before the runner does.
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /** Burooj tapped [choice] on an approval or question card: shown at once, delivered through the outbox. */
    fun answer(botId: String, cardId: String, choice: String) {
        viewModelScope.launch {
            // Like a message: stored and handed to the system together, so the system delivers the
            // tap even if Radio is closed first (T-228, T-238 F3).
            withContext(NonCancellable) {
                store.answer(botId, cardId, choice)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /** Burooj sent several [choices] on a multi-select question card, like [answer]. */
    fun answerChoices(botId: String, cardId: String, choices: List<String>) {
        viewModelScope.launch {
            // Like a message: stored and handed to the system together, so the system delivers the
            // tap even if Radio is closed first (T-228, T-238 F3).
            withContext(NonCancellable) {
                store.answerChoices(botId, cardId, choices)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /** Tries a message marked not sent again. */
    fun retry(botId: String, messageId: String) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                store.retry(botId, messageId)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    private val _loadingOlder = MutableStateFlow(false)

    /** Whether an older page is being fetched right now. */
    val loadingOlder: StateFlow<Boolean> = _loadingOlder.asStateFlow()

    /**
     * Fetches the next older page of [botId]'s conversation (the screen asks when Burooj scrolls back to
     * the top). Asking again while one is on its way does nothing, so a restless scroll never fetches
     * several pages at once.
     */
    fun loadOlder(botId: String) {
        if (!_loadingOlder.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                sync.loadOlder(botId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: the older page is still there to fetch later.
            } finally {
                _loadingOlder.value = false
            }
        }
    }

    /** Signal came back: try what's queued now instead of at the next retry. */
    fun networkAvailable() = runner.kick()

    override fun onCleared() {
        syncJob?.cancel()
        if (VisibleConversation.botId == syncBot) VisibleConversation.botId = null
    }

    private companion object {
        const val TAG = "RadioViewModel"
    }
}
