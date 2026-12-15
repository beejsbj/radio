package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Follows one bot's live stream for the length of a call, reconnecting where it left off. It owns
 * the [StreamCursor] a reconnect sends: the epoch the stream last opened in, and the newest seq
 * seen in that epoch.
 *
 * When the backend restarts, the stream opens again from 0 ([ConversationEvent.StreamOpened] with
 * `restarted`), so the cursor moves to the new epoch at seq 0 at once. Otherwise a second drop
 * before any event in the new epoch would reconnect with the old epoch's cursor, be told "restarted"
 * again, and tell the engine the turn it just sent was lost (a false "No answer").
 *
 * A second restart before any event in the new epoch isn't reported as a restart again: the cursor
 * is already at seq 0 in the new epoch, so the stream just replays from the start. The turn that
 * was running is then ended by the call engine's silence limit, not by a restart notice.
 */
internal class BotStreamFollower(
    private val backend: Backend,
    private val botId: String,
    private val isDone: () -> Boolean,
    private val onOpened: () -> Unit,
    private val onEvent: (ConversationEvent) -> Unit,
    private val onUnauthorized: (String?) -> Unit,
    private val log: (String) -> Unit,
    /** Where to resume, for a follow that takes over from another (T-354: after the call's own has ended). */
    startAt: StreamCursor? = null,
) {
    /** Where the next connection resumes. A fresh stream has no cursor until its first data event or a restart. */
    @Volatile var cursor: StreamCursor? = startAt
        private set

    suspend fun run() {
        var epoch: String? = null
        var backoffMs = FIRST_BACKOFF_MS
        while (!isDone()) {
            try {
                backend.events(botId, cursor).collect { event ->
                    backoffMs = FIRST_BACKOFF_MS
                    if (event is ConversationEvent.StreamOpened) {
                        epoch = event.epoch
                        // The numbering began again: resume from the start of the new epoch, not
                        // from the old epoch's seq.
                        if (event.restarted) cursor = StreamCursor(event.epoch, event.seq)
                        onOpened()
                    } else {
                        cursor = StreamCursor(epoch, event.seq)
                    }
                    onEvent(event)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException.Unauthorized) {
                onUnauthorized(e.message)
                return
            } catch (e: Exception) {
                log("bot stream dropped: ${e.message}")
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private companion object {
        const val FIRST_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 15_000L
    }
}

/**
 * A [BotStreamFollower] that outlives its call, for a take-back's watch (T-354). It is the follower and nothing else: it
 * holds no call, no transcript and no engine, only what it was built with. It ends when the watch [close]s it, and
 * whatever the watch does, after [maxMs] (the watch's own limit and a little more): the stream's heartbeat keeps a
 * healthy connection open for ever, so the follower's own `isDone` check, made only when a connection drops, is no bound.
 */
internal class AfterEndFollow(private val follower: BotStreamFollower, private val maxMs: Long) {
    private var job: kotlinx.coroutines.Job? = null

    val active: Boolean get() = job?.isActive == true

    fun start(scope: kotlinx.coroutines.CoroutineScope) {
        job = scope.launch { withTimeoutOrNull(maxMs) { follower.run() } }
    }

    /** The watch is done with it: ends the follow now, mid-stream. */
    fun close() {
        job?.cancel()
    }
}
