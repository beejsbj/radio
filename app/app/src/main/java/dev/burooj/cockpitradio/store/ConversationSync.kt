package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Whether the open conversation is following the backend's stream, and what is wrong if not. */
data class SyncStatus(
    val connected: Boolean = false,
    val problem: String? = null,
    /** Whether the bot is working on a turn right now (only known while connected). */
    val working: Boolean = false,
)

/**
 * Keeps one bot's stored conversation up to date from the backend: the live event stream and the
 * history pages, merged by [ConversationStore] into one copy without duplicates.
 *
 * The screen never waits for this. It reads the store, which already holds what was synced last
 * time; this runs behind it and fills in what happened since.
 */
class ConversationSync(
    private val backend: Backend,
    private val store: ConversationStore,
    private val pageSize: Int = 50,
) {
    /** One walk through history at a time: a catch-up and a "load older" both read and write the sync progress. */
    private val historyLock = Mutex()

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /**
     * Follows [botId] until cancelled: connects, catches up, merges the stream, and reconnects with
     * backoff when the connection drops. Offline is not an error here; the store keeps serving.
     */
    suspend fun follow(botId: String) {
        _status.value = SyncStatus()
        var backoffMs = FIRST_BACKOFF_MS
        while (true) {
            try {
                coroutineScope {
                    // The stream resumes after the last event this phone applied (kept in the store, so it
                    // survives an app restart too). With none yet it replays what the backend still holds, so
                    // anything published between the history snapshot and the connection is not missed.
                    val after = store.streamCursor(botId) ?: StreamCursor(null, 0L)
                    val stream = launch {
                        backend.events(botId, after).collect { event ->
                            // The first thing a stream says is that it is open, so a quiet bot, or a backend that
                            // has just restarted with nothing to replay, still shows as connected.
                            _status.update { it.copy(connected = true, problem = null) }
                            backoffMs = FIRST_BACKOFF_MS
                            store.apply(event)
                            when (event) {
                                is ConversationEvent.StreamOpened -> if (event.restarted) _status.update { it.copy(working = false) }
                                is ConversationEvent.Working -> _status.update { it.copy(working = event.working) }
                                is ConversationEvent.TurnStarted -> _status.update { it.copy(working = true) }
                                is ConversationEvent.TurnCompleted -> _status.update { it.copy(working = false) }
                                else -> Unit
                            }
                        }
                    }
                    try {
                        catchUp(botId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // History trouble alone shouldn't drop a working stream; the next reconnect retries it.
                        _status.update { it.copy(problem = "History unavailable: ${e.message}") }
                    }
                    stream.join()
                }
                _status.value = SyncStatus(problem = "Reconnecting…")
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException.Unauthorized) {
                _status.value = SyncStatus(problem = e.message)
            } catch (e: Exception) {
                _status.value = SyncStatus(problem = e.message ?: "Disconnected")
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /**
     * Pulls history pages newest-first until they reach what an earlier catch-up already stored, however
     * many pages that takes, so the stored conversation has no hole however long the phone was away. The
     * first catch-up for a bot takes just the newest page; [loadOlder] walks further back on demand.
     */
    suspend fun catchUp(botId: String) = historyLock.withLock {
        val state = store.syncState(botId)
        var before: Long? = null
        var newest: Long? = null
        var oldestCursor: Long? = null
        var reachedStart = false
        while (true) {
            val page = backend.history(botId, before, pageSize)
            store.apply(page)
            if (newest == null) newest = page.messages.lastOrNull()?.position
            oldestCursor = page.nextBefore
            reachedStart = page.nextBefore == null
            val lowest = page.messages.firstOrNull()?.position
            val reachedWatermark = state.watermark != null && (lowest == null || lowest <= state.watermark)
            if (state.watermark == null || reachedWatermark || page.nextBefore == null) break
            // Each page must reach further back than the last, or this would never end.
            if (before != null && page.nextBefore >= before) break
            before = page.nextBefore
        }
        val firstSync = state.watermark == null
        store.saveSyncState(
            botId,
            SyncState(
                watermark = newest ?: state.watermark,
                olderCursor = if (firstSync) oldestCursor else state.olderCursor,
                atStart = if (firstSync) reachedStart else state.atStart,
            ),
        )
    }

    /** Fetches the next older page into the store. Returns false when there is nothing older. */
    suspend fun loadOlder(botId: String): Boolean = historyLock.withLock {
        val state = store.syncState(botId)
        val cursor = state.olderCursor
        if (state.atStart || cursor == null) return@withLock false
        val page = backend.history(botId, cursor, pageSize)
        store.apply(page)
        store.saveSyncState(botId, state.copy(olderCursor = page.nextBefore, atStart = page.nextBefore == null))
        true
    }

    private companion object {
        const val FIRST_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 15_000L
    }
}
