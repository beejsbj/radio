package dev.burooj.cockpitradio.botchat

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.store.Drain
import dev.burooj.cockpitradio.store.SqlDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

/** One of Burooj's Bot Chat messages on its way, or [notSentReason] when the backend refused it for good. */
data class BotChatSend(val botId: String, val id: String, val text: String, val state: State, val notSentReason: String?, val queuedAt: String) {
    /**
     * FORWARDED: the gateway was mid-turn and passed it to the session's owner, which didn't confirm in time
     * (`SESSION_OWNER_UNCONFIRMED`). It may have been taken, under an id of the owner's own, so it is never sent again.
     */
    enum class State { QUEUED, SENT, NOT_SENT, FORWARDED }
}

/**
 * Burooj's Bot Chat sends until the backend takes them (T-268), in their own database (`botchat.db`): a Bot
 * Chat's messages live in its Hermes Agent session, so this is all of it the phone keeps. A sent one stays a
 * while, so the screen shows it until the session's copy arrives.
 */
class BotChatSends private constructor(
    private val openDatabase: () -> SqlDatabase,
    private val io: CoroutineDispatcher,
    private val clock: () -> String,
) {
    constructor(db: SqlDatabase, io: CoroutineDispatcher = Dispatchers.IO, clock: () -> String = { Instant.now().toString() }) :
        this({ db }, io, clock)

    private val lock = Mutex()
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val db: SqlDatabase by lazy {
        openDatabase().also {
            it.execute(
                """CREATE TABLE IF NOT EXISTS bot_chat_send (
                     seq INTEGER PRIMARY KEY AUTOINCREMENT,
                     bot TEXT NOT NULL, id TEXT NOT NULL, text TEXT NOT NULL,
                     state TEXT NOT NULL, reason TEXT, queued_at TEXT NOT NULL,
                     UNIQUE (bot, id))""",
            )
        }
    }

    private suspend fun <T> read(body: () -> T): T = withContext(io) { lock.withLock { body() } }

    private suspend fun <T> write(body: () -> T): T = withContext(io) { lock.withLock { db.transaction(body) } }
        .also { changed.tryEmit(Unit) }

    suspend fun queue(botId: String, id: String, text: String) = write {
        db.execute(
            "INSERT OR IGNORE INTO bot_chat_send (bot, id, text, state, queued_at) VALUES (?, ?, ?, 'queued', ?)",
            botId, id, text, clock(),
        )
        // Taken ones (sent, or forwarded) are kept only until the screen has the session's copy; the newest few are plenty.
        db.execute(
            """DELETE FROM bot_chat_send WHERE bot = ? AND state IN ('sent', 'forwarded') AND seq NOT IN
                 (SELECT seq FROM bot_chat_send WHERE bot = ? AND state IN ('sent', 'forwarded') ORDER BY seq DESC LIMIT $KEEP_SENT)""",
            botId, botId,
        )
    }

    suspend fun next(botId: String): BotChatSend? = read {
        db.query("SELECT * FROM bot_chat_send WHERE bot = ? AND state = 'queued' ORDER BY seq LIMIT 1", botId).firstOrNull()?.let(::row)
    }

    suspend fun botsWithQueued(): List<String> = read {
        db.query("SELECT DISTINCT bot FROM bot_chat_send WHERE state = 'queued' ORDER BY bot").map { it["bot"] as String }
    }

    suspend fun markSent(botId: String, id: String) = write {
        db.execute("UPDATE bot_chat_send SET state = 'sent', reason = NULL WHERE bot = ? AND id = ?", botId, id)
    }

    suspend fun markNotSent(botId: String, id: String, reason: String) = write {
        db.execute("UPDATE bot_chat_send SET state = 'not_sent', reason = ? WHERE bot = ? AND id = ?", reason, botId, id)
    }

    /** The busy session's owner may have taken it (`SESSION_OWNER_UNCONFIRMED`): never sent again, and [retry] leaves it be. */
    suspend fun markForwarded(botId: String, id: String) = write {
        db.execute("UPDATE bot_chat_send SET state = 'forwarded', reason = NULL WHERE bot = ? AND id = ?", botId, id)
    }

    /** Queues a message that wasn't sent again, under its own id. Only a refused one: a forwarded one may be in the session. */
    suspend fun retry(botId: String, id: String) = write {
        db.execute("UPDATE bot_chat_send SET state = 'queued', reason = NULL WHERE bot = ? AND id = ? AND state = 'not_sent'", botId, id)
    }

    /** [botId]'s sends, oldest first, each time they change. */
    fun sends(botId: String): Flow<List<BotChatSend>> = changed.onStart { emit(Unit) }.map {
        read { db.query("SELECT * FROM bot_chat_send WHERE bot = ? ORDER BY seq", botId).map(::row) }
    }

    private fun row(r: Map<String, Any?>) = BotChatSend(
        botId = r["bot"] as String,
        id = r["id"] as String,
        text = r["text"] as String,
        state = when (r["state"]) {
            "sent" -> BotChatSend.State.SENT
            "not_sent" -> BotChatSend.State.NOT_SENT
            "forwarded" -> BotChatSend.State.FORWARDED
            else -> BotChatSend.State.QUEUED
        },
        notSentReason = r["reason"] as String?,
        queuedAt = r["queued_at"] as String,
    )

    companion object {
        const val KEEP_SENT = 20

        /** Opened on first use, off the caller's thread (the app builds this on the main thread). */
        fun opening(open: () -> SqlDatabase, io: CoroutineDispatcher = Dispatchers.IO) =
            BotChatSends(open, io) { Instant.now().toString() }
    }
}

/**
 * Delivers Burooj's Bot Chat sends, in order, as the Radio conversation's [dev.burooj.cockpitradio.store.Outbox]
 * does: the same id on every attempt (the backend's idempotency key), so a lost answer is safe to repeat. Only a
 * failure that may pass is tried again (unreachable, 503 while the gateway drains or is busy). A refusal for good
 * (a 4xx: 422 `bot_chat_refused`, 409, 404 `no_bot_chat`) is marked not sent at once and never retried, except
 * `SESSION_OWNER_UNCONFIRMED`: Hermes Agent handed it to the busy session's owner, which may have stored it under an
 * id of its own, so it is marked forwarded and offers no Try again.
 *
 * shortcut: a failure that may pass is retried with no cap (the screen backs off to 30 s; the system's worker backs
 * off as WorkManager does), so a bot that never comes back keeps a send queued; upgrade with a cap or an age limit
 * that marks it not sent, if queued sends are seen to pile up.
 */
class BotChatOutbox(private val sends: BotChatSends, private val backend: Backend) {
    private val lease = Mutex()

    suspend fun drainAll(): Drain = lease.withLock {
        var retry: Drain.WillRetry? = null
        for (bot in sends.botsWithQueued()) {
            val result = drainLeased(bot)
            if (result is Drain.WillRetry) retry = result
        }
        retry ?: Drain.Done
    }

    // shortcut: the plugin's 422 names the gateway's reason only in its message; read it there until the contract
    // gives the reason a field of its own.
    private val BackendException.forwarded get() =
        this is BackendException.Http && status == 422 && message?.contains(UNCONFIRMED) == true

    private companion object {
        const val UNCONFIRMED = "SESSION_OWNER_UNCONFIRMED"
    }

    suspend fun drain(botId: String): Drain = lease.withLock { drainLeased(botId) }

    private suspend fun drainLeased(botId: String): Drain {
        while (true) {
            val next = sends.next(botId) ?: return Drain.Done
            try {
                backend.sendBotChat(botId, next.text, next.id)
                sends.markSent(botId, next.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException) {
                if (e.retryable) return Drain.WillRetry(e.message ?: e.toString())
                if (e.forwarded) {
                    sends.markForwarded(botId, next.id)
                    continue
                }
                sends.markNotSent(botId, next.id, e.message ?: e.toString())
            } catch (e: Exception) {
                return Drain.WillRetry(e.message ?: e.toString())
            }
        }
    }
}
