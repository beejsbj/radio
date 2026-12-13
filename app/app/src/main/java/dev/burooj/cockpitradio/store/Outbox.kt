package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

sealed interface Drain {
    /** Nothing is waiting any more. */
    data object Done : Drain

    /** The backend can't be reached right now (or is failing); what is queued stays queued. */
    data class WillRetry(val reason: String) : Drain
}

/**
 * Delivers what Burooj sent, in order, until the backend accepts each message.
 *
 * Exactly once comes from two things together: the message keeps the same id on every attempt, and
 * the backend treats that id as an idempotency key, so an attempt whose answer was lost does no
 * harm when it is repeated. A message is only forgotten from the queue after the backend says it
 * has it (or the backend's own echo or history says so first).
 */
class Outbox(private val store: ConversationStore, private val backend: Backend) {
    suspend fun drain(botId: String): Drain {
        while (true) {
            // Read the queue again each time: an echo or history page may have confirmed the message meanwhile.
            val next = store.nextPending(botId) ?: return Drain.Done
            try {
                backend.sendText(botId, next.text, next.id)
                store.markSent(botId, next.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException) {
                if (e.retryable) return Drain.WillRetry(e.message ?: e.toString())
                // It can never be accepted as it is: mark it, and let the messages behind it through.
                store.markNotSent(botId, next.id, e.message ?: e.toString())
            } catch (e: Exception) {
                // Anything else (a broken connection that slipped past the client, a bug in a decoder) must
                // not end the runner for the rest of the app's life: the message stays queued and is retried.
                // Repeating is safe, because the id is the idempotency key.
                return Drain.WillRetry(e.message ?: e.toString())
            }
        }
    }
}

/**
 * Runs the [Outbox] for as long as the app lives: once at the start, whenever [kick]ed (a message
 * was queued, signal came back), and again after a wait that grows from a second to half a minute
 * for as long as something is still queued.
 */
class OutboxRunner(private val outbox: Outbox, private val store: ConversationStore) {
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    fun kick() {
        kicks.trySend(Unit)
    }

    suspend fun run() {
        var retryInMs: Long? = null
        var backoffMs = FIRST_RETRY_MS
        while (true) {
            var willRetry = false
            for (bot in store.botsWithPending()) {
                if (outbox.drain(bot) is Drain.WillRetry) willRetry = true
            }
            if (willRetry) {
                retryInMs = backoffMs
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_RETRY_MS)
            } else {
                retryInMs = null
                backoffMs = FIRST_RETRY_MS
            }
            val wait = retryInMs
            if (wait == null) kicks.receive() else withTimeoutOrNull(wait) { kicks.receive() }
        }
    }

    private companion object {
        const val FIRST_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
    }
}
