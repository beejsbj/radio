package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CorrectionPermit
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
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
 * A reconnect in the same epoch at seq 0 replays without a new restart notice.
 * A different epoch is a real restart even at seq 0, where no second GET is needed.
 */
internal class BotStreamFollower(
    private val backend: Backend,
    private val botId: String,
    private val isDone: () -> Boolean,
    private val onOpened: () -> Unit,
    private val onEvent: (ConversationEvent) -> Unit,
    private val onUnauthorized: (String?) -> Unit,
    private val log: (String) -> Unit,
    private val dispatch: (() -> Unit) -> Unit = { it() },
) {
    /** The live subscription's starting point, then the last event processed. */
    var cursor: StreamCursor? = null
        private set

    // A hand-off can use a saved replay position. A new Direct turn needs a live reader too.
    private val subscribed = MutableStateFlow<Subscription?>(null)

    // Each subscription owns its backlog. A cancelled reader may leave buffered
    // events behind, but neither those events nor its permits survive reconnect.
    private class Subscription {
        @Volatile var closed = false
            private set
        fun close() = synchronized(pending) { closed = true }
        @Volatile var generation = Any()
        private val pending = MutableStateFlow(0)

        fun received() = synchronized(pending) { pending.value += 1 }
        fun applied() = synchronized(pending) { pending.value -= 1 }

        private suspend fun claimWhenCurrent(claim: () -> Boolean): Boolean {
            while (true) {
                synchronized(pending) {
                    if (closed) return false
                    if (pending.value == 0) return claim()
                }
                pending.first { it == 0 }
            }
        }

        fun permit(): CorrectionPermit? {
            val original = generation
            if (closed) return null
            return CorrectionPermit(
                // The send scope can outlive the serial queue at End.
                whenCurrent = { claim -> withTimeoutOrNull(5_000L) { claimWhenCurrent(claim) } ?: false },
                connected = { !closed && generation === original },
            )
        }
    }

    @Volatile private var connection: Subscription? = null

    fun correctionPermit(): CorrectionPermit? = connection?.permit()

    val readyForDirect: Boolean
        get() = subscribed.value?.closed == false

    suspend fun awaitDirect(deadline: Long, now: () -> Long): Boolean {
        // The reader can close after waking us. A reconnect may still admit this one POST.
        while (awaitBaseline(deadline - now(), direct = true)) {
            if (now() >= deadline) return false
            if (readyForDirect) return true
        }
        return false
    }

    private suspend fun awaitBaseline(remainingMs: Long, direct: Boolean): Boolean =
        withTimeoutOrNull(remainingMs) {
            subscribed.first { it != null && (!direct || !it.closed) }
        } != null

    /** Subscribe before the one-shot POST. A timeout here is a definite non-send.
     * Never time out the POST itself as a refusal: the bot may already have acted. */
    suspend fun sendHandOff(action: CallAction.StartHandOff, admit: () -> Boolean = { true }): RunEvent? {
        require(action.bot.id == botId)
        if (!awaitBaseline(BASELINE_WAIT_MS, direct = false)) {
            return RunEvent.TurnCompleted(botId, null, action.clientTurnId, "failure")
        }
        if (!admit()) return null // End or a roster change already accounted for this attempt.
        return CallRuntime.sendHandOff(backend, action, log)
    }

    suspend fun run() {
        var epoch: String? = null
        var sawEvent = false
        var backoffMs = FIRST_BACKOFF_MS
        while (!isDone()) {
            val reader = Subscription()
            try {
                val events = if (backend is HermesBackend)
                    backend.eventsForCall(botId, cursor, reader::received, reader::close)
                else backend.events(botId, cursor).onEach { reader.received() }
                events.collect { event ->
                    backoffMs = FIRST_BACKOFF_MS
                    if (event is ConversationEvent.StreamOpened) {
                        connection = reader
                        epoch = event.epoch
                        // Save the live baseline before admitting a POST. It can finish during
                        // a disconnect before even its echo arrives. On restart this is seq 0.
                        cursor = if (event.resumable) StreamCursor(epoch, event.seq) else null
                        subscribed.value = if (cursor != null) reader else null
                        onOpened()
                    } else if (event.seq > 0) {
                        cursor = StreamCursor(epoch, event.seq)
                        sawEvent = true
                        subscribed.value = reader // An older backend supplied no opening cursor.
                    }
                    if ((event is ConversationEvent.Unknown || event is ConversationEvent.TurnStarted ||
                            event is ConversationEvent.TurnCompleted) && event.toRunEvent() is RunEvent.ReplayGap)
                        reader.generation = Any()
                    dispatch {
                        onEvent(event)
                        reader.applied()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException.Unauthorized) {
                reader.close()
                onUnauthorized(e.message)
                return
            } catch (e: Exception) {
                reader.close()
                log("bot stream dropped: ${e.message}")
            } finally {
                reader.close()
                connection = null
                // Preserve the initial wait for a fresh connection if we know it dropped
                // before any event. Keep the cursor for a POST already admitted.
                if (!sawEvent && !isDone()) subscribed.value = null
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    companion object {
        const val BASELINE_WAIT_MS = 5_000L
        private const val FIRST_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 15_000L
    }
}
