package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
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
    /** Where a walk through history reports itself: positions and counts only, never message text. */
    private val log: (String) -> Unit = {},
) {
    /** One walk through history at a time: a catch-up and a "load older" both read and write the sync progress. */
    private val historyLock = Mutex()

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** The followed conversation has closed: its status goes with it, so the next one doesn't open showing it. */
    fun forget() {
        _status.value = SyncStatus()
    }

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
     * Brings the stored conversation up to date from history, newest page first, however many pages that
     * takes, so there is no hole however long the phone was away. The first catch-up for a bot takes just the
     * newest page; [loadOlder] walks further back on demand.
     *
     * The progress is saved with every page, so a connection that dies part-way is carried on by the next
     * one, not started again from the newest page (T-229). The sync state holds:
     *  - the **watermark**: the newest position stored;
     *  - the **gap**: while a walk is unfinished, the range below the watermark that it has not yet reached,
     *    from [Gap.cursor] (the `before` that fetches its next page) down to [Gap.floor] (the newest position
     *    stored below it).
     *
     * A catch-up first fetches whatever is newer than the watermark. If that is cut short, it moves the
     * watermark up and widens the gap over the part still missing (a refetch of what lies inside is
     * harmless: pages merge by message id). It then resumes the gap.
     */
    suspend fun catchUp(botId: String) = historyLock.withLock { catchUpLocked(botId) }

    private suspend fun catchUpLocked(botId: String) {
        // A history file made afresh is seen at the first page it answers; the walk then starts over, once.
        repeat(2) { if (walk(botId)) return }
        throw IllegalStateException("The backend's history log changed twice during one catch-up")
    }

    /** One catch-up. False when the page's log was not the one synced from: progress is forgotten, run it again. */
    private suspend fun walk(botId: String): Boolean {
        var state = store.syncState(botId)
        // The newest part: pages from the top down until they reach what is already stored.
        // What this walk must reach: the newest position stored before it began (the walk itself moves the watermark).
        val stored = state.watermark
        val gapAtStart = state.gap
        val belowNewest = gapAtStart?.floor ?: stored
        var before: Long? = null
        var newest: Long? = null
        while (true) {
            val page = backend.history(botId, before, pageSize)
            if (logChanged(botId, state, page)) return false
            state = state.copy(logId = state.logId ?: page.logId)
            if (newest == null) newest = page.messages.lastOrNull()?.position
            val lowest = page.messages.firstOrNull()?.position
            val first = stored == null
            val joined = stored != null && (lowest == null || lowest <= stored)
            // Each page must reach further back than the last, or this would never end.
            val stuck = page.nextBefore == null || (before != null && page.nextBefore >= before)
            state = when {
                first -> state.copy(watermark = newest, olderCursor = page.nextBefore, atStart = page.nextBefore == null)
                // Joined: the part this walk was missing is now stored, so the gap it was building goes away and an
                // older one (from an earlier walk) is what is left.
                joined || stuck -> state.copy(watermark = newest ?: stored, gap = gapAtStart)
                else -> state.copy(watermark = newest, gap = Gap(floor = belowNewest!!, cursor = page.nextBefore))
            }
            store.apply(page, state)
            log("newer page before=$before got=${page.messages.size} lowest=$lowest watermark=${state.watermark} gap=${state.gap}")
            if (first || joined || stuck) break
            before = page.nextBefore
        }
        // What an earlier, unfinished walk left: carry on from its cursor.
        while (true) {
            val gap = state.gap ?: break
            val page = backend.history(botId, gap.cursor, pageSize)
            if (logChanged(botId, state, page)) return false
            val lowest = page.messages.firstOrNull()?.position
            val done = lowest == null || lowest <= gap.floor || page.nextBefore == null || page.nextBefore >= gap.cursor
            state = state.copy(gap = if (done) null else Gap(gap.floor, page.nextBefore))
            store.apply(page, state)
            log("resuming gap cursor=${gap.cursor} floor=${gap.floor} got=${page.messages.size} lowest=$lowest left=${state.gap}")
            if (done) break
        }
        return true
    }

    /**
     * Whether [page] comes from another history log than the one [state] was synced from. If so, the
     * positions held are forgotten (the messages stay) and the caller starts over. A page that names no
     * log, or progress that names none yet, never counts as a change.
     */
    private suspend fun logChanged(botId: String, state: SyncState, page: HistoryPage): Boolean {
        val id = page.logId
        if (id == null || state.logId == null || id == state.logId) return false
        store.forgetHistoryPositions(botId, id)
        return true
    }

    /** Fetches the next older page into the store. Returns false when there is nothing older. */
    suspend fun loadOlder(botId: String): Boolean = historyLock.withLock {
        val state = store.syncState(botId)
        val cursor = state.olderCursor
        if (state.atStart || cursor == null) return@withLock false
        val page = backend.history(botId, cursor, pageSize)
        if (logChanged(botId, state, page)) {
            // The cursor meant a place in the old log; sync again from the newest page of the new one.
            catchUpLocked(botId)
            return@withLock true
        }
        store.apply(page, state.copy(olderCursor = page.nextBefore, atStart = page.nextBefore == null, logId = state.logId ?: page.logId))
        true
    }

    private companion object {
        const val FIRST_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 15_000L
    }
}
