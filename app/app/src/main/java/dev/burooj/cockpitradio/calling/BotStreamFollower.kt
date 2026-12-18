package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
) {
    /** A live-only connection has no replay point until its first event. */
    var cursor: StreamCursor? = null
        private set

    private val subscribed = MutableStateFlow(false)

    /** Subscribe before the one-shot POST. A timeout here is a definite non-send.
     * Never time out the POST itself as a refusal: the bot may already have acted. */
    suspend fun sendHandOff(action: CallAction.StartHandOff, admit: () -> Boolean = { true }): RunEvent? {
        require(action.bot.id == botId)
        if (withTimeoutOrNull(5_000L) { subscribed.first { it } } == null) {
            return RunEvent.TurnCompleted(botId, null, action.clientTurnId, "failure")
        }
        if (!admit()) return null // End or a roster change already accounted for this attempt.
        return CallRuntime.sendHandOff(backend, action, log)
    }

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
                        subscribed.value = true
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
            } finally {
                // With a cursor the next connection replays. Without one, wait for a fresh
                // subscription. Ending the call still lets its already queued sends finish.
                if (cursor == null && !isDone()) subscribed.value = false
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
