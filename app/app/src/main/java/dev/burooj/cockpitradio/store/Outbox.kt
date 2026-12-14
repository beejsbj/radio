package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ContractCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 *
 * Only one drain runs at a time: the in-app [OutboxRunner] and the background worker (T-228) share
 * one Outbox per process, and whichever comes second waits for the lease. Each reads the queue
 * only after it holds the lease, so it sees what the first one already delivered. A holder that is
 * cancelled mid-send (the screen went away) lets go of the lease, and its message, still queued, is
 * sent again by whoever drains next, under the same id.
 */
class Outbox(private val store: ConversationStore, private val backend: Backend) {
    private val lease = Mutex()

    /** Delivers what is queued for every bot, taking the lease once for the whole pass. */
    suspend fun drainAll(): Drain = lease.withLock {
        var retry: Drain.WillRetry? = null
        for (bot in store.botsWithPending()) {
            val result = drainLeased(bot)
            if (result is Drain.WillRetry) retry = result
        }
        retry ?: Drain.Done
    }

    suspend fun drain(botId: String): Drain = lease.withLock { drainLeased(botId) }

    /** Messages first, then taps on cards (T-222), all under the one lease. */
    private suspend fun drainLeased(botId: String): Drain {
        val messages = drainMessages(botId)
        return if (messages is Drain.WillRetry) messages else drainAnswers(botId)
    }

    /**
     * Delivers taps on approval and question cards (T-222). The same rules as messages: the card's id
     * makes a repeat harmless (the backend answers a repeated answer as a duplicate), and a card that
     * can no longer take the answer (closed, or unknown after a restart) is marked so, not retried.
     * One that Hermes Agent refused to take from Radio is marked refused: it is still open, but
     * trying again would be refused again.
     */
    private suspend fun drainAnswers(botId: String): Drain {
        while (true) {
            val next = store.nextPendingAnswer(botId) ?: return Drain.Done
            try {
                when {
                    next.approval -> backend.answerApproval(botId, next.id, next.answer)
                    next.answers != null -> backend.answerQuestionChoices(botId, next.id, next.answers)
                    else -> backend.answerQuestion(botId, next.id, next.answer)
                }
                store.markAnswerSent(botId, next.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException.NotPermitted) {
                store.markAnswerRefused(botId, next.id)
            } catch (e: BackendException) {
                if (e.retryable) return Drain.WillRetry(e.message ?: e.toString())
                store.markAnswerClosed(botId, next.id)
            } catch (e: Exception) {
                return Drain.WillRetry(e.message ?: e.toString())
            }
        }
    }

    private suspend fun drainMessages(botId: String): Drain {
        while (true) {
            // Read the queue again each time: an echo or history page may have confirmed the message meanwhile.
            val next = store.nextPending(botId) ?: return Drain.Done
            if (next.missingAttachment) {
                // The phone no longer has a file this message was queued with (cleared storage, a bug):
                // sending the rest would silently drop it, and waiting would never help.
                store.markNotSent(botId, next.id, "A file attached to this message is no longer on this phone.")
                continue
            }
            try {
                when {
                    // A recording sent as what it is (T-224), in the same queue and the same order as typed messages.
                    next.kind == ContractCodec.VOICE_MESSAGE -> backend.sendVoiceMessage(botId, next.text, next.id)
                    next.attachments.isEmpty() -> backend.sendText(botId, next.text, next.id)
                    else -> backend.sendMessage(botId, next.text, next.id, next.attachments)
                }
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
class OutboxRunner(private val outbox: Outbox) {
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    fun kick() {
        kicks.trySend(Unit)
    }

    suspend fun run() {
        var retryInMs: Long? = null
        var backoffMs = FIRST_RETRY_MS
        while (true) {
            if (outbox.drainAll() is Drain.WillRetry) {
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
