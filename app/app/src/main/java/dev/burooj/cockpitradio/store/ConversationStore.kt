package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.Transcript
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What a screen shows for one bot: its messages in order, and whether older ones can still be fetched. */
data class Conversation(val messages: List<ChatMessage> = emptyList(), val hasOlder: Boolean = false)

/** A message Burooj sent that the backend hasn't accepted yet. */
data class PendingSend(val botId: String, val id: String, val text: String)

/**
 * How far a bot's conversation has been synced from history pages.
 *
 * [watermark] is the newest history position a catch-up has stored, so the next catch-up knows
 * where to stop. [olderCursor] is the `before` that fetches the next older page, and [atStart]
 * says the oldest message is already stored.
 */
data class SyncState(val watermark: Long? = null, val olderCursor: Long? = null, val atStart: Boolean = false)

/**
 * The phone's copy of every conversation: one continuous conversation per bot, kept in a local
 * database. The screens read only from here ([conversation]); the sync ([ConversationSync]) and
 * the outbox ([Outbox]) are the only writers.
 *
 * One message is one row, whichever way it arrived: queued by Burooj, echoed on the live stream, or
 * read from a history page. A message's id is the key, so arriving twice by different routes is the
 * same message, and a message that is complete never goes back to being partial.
 *
 * Order is: what the backend has confirmed, by its timestamp and then its history position, then
 * Burooj's unsent messages in the order he sent them.
 */
class ConversationStore(
    private val db: SqlDatabase,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> String = ::nowIso,
) {
    private val writeLock = Mutex()
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        db.execute(
            """CREATE TABLE IF NOT EXISTS message (
                bot        TEXT    NOT NULL,
                id         TEXT    NOT NULL,
                author     TEXT    NOT NULL,           -- 'burooj', 'bot', or 'notice' (the app speaking about the conversation)
                text       TEXT    NOT NULL,
                complete   INTEGER NOT NULL,           -- 0 while a bot message is still being written
                delivery   TEXT    NOT NULL,           -- 'sending', 'sent' or 'failed' (Burooj's messages; others are 'sent')
                created_at TEXT    NOT NULL,           -- the backend's time, or the phone's until it confirms
                position   INTEGER,                    -- the backend's history position, once a page has covered it
                error      TEXT,
                turn       TEXT,                       -- the turn a bot message belongs to, so a turn ending closes only its own
                PRIMARY KEY (bot, id)
            )""",
        )
        db.execute(
            """CREATE TABLE IF NOT EXISTS bot (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, description TEXT, color TEXT, face_url TEXT,
                is_default INTEGER NOT NULL, sort INTEGER NOT NULL
            )""",
        )
        db.execute(
            """CREATE TABLE IF NOT EXISTS sync_state (
                bot          TEXT PRIMARY KEY,
                watermark    INTEGER,
                older_cursor INTEGER,
                at_start     INTEGER NOT NULL,
                stream_epoch TEXT,                     -- the backend run the stream's seq counts in
                stream_seq   INTEGER,                  -- the last stream event applied, so a reconnect resumes after it
                working      INTEGER                   -- whether a turn was running when the stream last said
            )""",
        )
        migrate()
    }

    /**
     * The schema is version 1. A database a development build of T-210 created (before the turn and
     * stream-cursor columns existed) has no version; it is brought up to 1 in place. The next schema
     * change adds a step here keyed on the version, rather than dropping what is stored.
     */
    private fun migrate() {
        val version = db.query("PRAGMA user_version").single().values.single() as Long
        if (version >= SCHEMA_VERSION) return
        addColumnIfMissing("message", "turn", "TEXT")
        addColumnIfMissing("sync_state", "stream_epoch", "TEXT")
        addColumnIfMissing("sync_state", "stream_seq", "INTEGER")
        addColumnIfMissing("sync_state", "working", "INTEGER")
        db.execute("PRAGMA user_version = $SCHEMA_VERSION")
    }

    private fun addColumnIfMissing(table: String, column: String, type: String) {
        if (db.query("PRAGMA table_info($table)").none { it["name"] == column }) {
            db.execute("ALTER TABLE $table ADD COLUMN $column $type")
        }
    }

    // The bot list, so the first screen opens offline too ------------------------------------------

    /** The bots as the backend last listed them, in its order; empty before the first successful list. */
    suspend fun bots(): List<Bot> = withContext(io) {
        db.query("SELECT id, name, description, color, face_url, is_default FROM bot ORDER BY sort").map {
            Bot(
                id = it["id"] as String,
                name = it["name"] as String,
                description = it["description"] as String?,
                color = it["color"] as String?,
                faceUrl = it["face_url"] as String?,
                isDefault = it["is_default"] == 1L,
            )
        }
    }

    suspend fun saveBots(bots: List<Bot>) = write {
        db.execute("DELETE FROM bot")
        bots.forEachIndexed { i, b ->
            db.execute(
                "INSERT INTO bot (id, name, description, color, face_url, is_default, sort) VALUES (?, ?, ?, ?, ?, ?, ?)",
                b.id, b.name, b.description, b.color, b.faceUrl, if (b.isDefault) 1 else 0, i,
            )
        }
    }

    /** Emits [botId]'s stored conversation at once, and again after every change to it. */
    fun conversation(botId: String): Flow<Conversation> =
        changed.onStart { emit(Unit) }
            .map { load(botId) }
            .distinctUntilChanged()

    private suspend fun load(botId: String): Conversation = withContext(io) {
        val rows = db.query(
            """SELECT id, author, text, complete, delivery, error FROM message WHERE bot = ?
               ORDER BY (author = 'burooj' AND delivery <> 'sent'),
                        CASE WHEN author = 'burooj' AND delivery <> 'sent' THEN '' ELSE created_at END,
                        COALESCE(position, 9223372036854775807), rowid""",
            botId,
        )
        val messages = rows.map { row ->
            ChatMessage(
                id = row["id"] as String,
                author = when (row["author"]) {
                    "burooj" -> Author.Burooj
                    "notice" -> Author.Notice
                    else -> Author.Bot
                },
                text = row["text"] as String,
                streaming = row["complete"] == 0L,
                delivery = when (row["delivery"]) {
                    "sending" -> Delivery.Sending
                    "failed" -> Delivery.Failed
                    else -> Delivery.Sent
                },
                problem = (row["error"] as? String)?.takeIf { row["delivery"] == "failed" },
            )
        }
        val state = readState(botId)
        Conversation(messages, hasOlder = state.watermark != null && !state.atStart)
    }

    private suspend fun <T> write(body: () -> T): T {
        val result = writeLock.withLock { withContext(io) { db.transaction(body) } }
        changed.tryEmit(Unit)
        return result
    }

    // Sending -------------------------------------------------------------------------------------

    /** Shows Burooj's message at once, as pending, and keeps it until the backend accepts it. */
    suspend fun queueSend(botId: String, text: String, clientMessageId: String) = write {
        db.execute(
            "INSERT OR IGNORE INTO message (bot, id, author, text, complete, delivery, created_at) VALUES (?, ?, 'burooj', ?, 1, 'sending', ?)",
            botId, clientMessageId, text, clock(),
        )
    }

    /** The oldest message of [botId] still waiting to be accepted, or null. */
    suspend fun nextPending(botId: String): PendingSend? = withContext(io) {
        db.query(
            "SELECT id, text FROM message WHERE bot = ? AND author = 'burooj' AND delivery = 'sending' ORDER BY rowid LIMIT 1",
            botId,
        ).firstOrNull()?.let { PendingSend(botId, it["id"] as String, it["text"] as String) }
    }

    suspend fun botsWithPending(): List<String> = withContext(io) {
        db.query("SELECT DISTINCT bot FROM message WHERE author = 'burooj' AND delivery = 'sending'").map { it["bot"] as String }
    }

    /** The backend has the message. A no-op if something else (the stream's echo) already said so. */
    suspend fun markSent(botId: String, id: String) = write {
        db.execute("UPDATE message SET delivery = 'sent', error = NULL WHERE bot = ? AND id = ? AND author = 'burooj'", botId, id)
    }

    /** The backend will never accept this message; keep it, marked, so Burooj can try again or let it go. */
    suspend fun markNotSent(botId: String, id: String, reason: String) = write {
        db.execute(
            "UPDATE message SET delivery = 'failed', error = ? WHERE bot = ? AND id = ? AND author = 'burooj' AND delivery = 'sending'",
            reason, botId, id,
        )
    }

    /** Puts a message marked not sent back in the queue (with its original id, so it still can't arrive twice). */
    suspend fun retry(botId: String, id: String) = write {
        db.execute(
            "UPDATE message SET delivery = 'sending', error = NULL WHERE bot = ? AND id = ? AND author = 'burooj' AND delivery = 'failed'",
            botId, id,
        )
    }

    // Merging -------------------------------------------------------------------------------------

    /**
     * Merges one live event. Safe to apply twice, or out of step with a history page: an event at or
     * below the stream cursor has already been applied and is skipped, and every merge is also
     * idempotent, so a replay after a reconnect or a restart changes nothing.
     */
    suspend fun apply(event: ConversationEvent) = write {
        if (event is ConversationEvent.StreamOpened) {
            opened(event)
            return@write
        }
        val cursor = readCursor(event.botId)
        if (event.seq > 0 && cursor != null && event.seq <= cursor.seq) return@write
        applyEvent(event)
        if (event.seq > 0) saveCursor(event.botId, cursor?.epoch, event.seq)
    }

    private fun applyEvent(event: ConversationEvent) {
        when (event) {
            is ConversationEvent.UserMessage -> {
                val id = event.clientMessageId ?: event.messageId
                val at = event.at.ifEmpty { clock() }
                if (exists(event.botId, id)) {
                    // The backend has it: adopt its time, and stop treating it as pending.
                    db.execute(
                        "UPDATE message SET delivery = 'sent', error = NULL, created_at = ? WHERE bot = ? AND id = ? AND author = 'burooj'",
                        at, event.botId, id,
                    )
                } else {
                    insert(event.botId, id, "burooj", event.text, complete = true, createdAt = at, position = null)
                }
            }
            is ConversationEvent.BotText -> {
                val at = event.at.ifEmpty { clock() }
                if (!exists(event.botId, event.messageId)) {
                    insert(event.botId, event.messageId, "bot", cleaned(event.text), event.complete, at, null, turn = event.turnId)
                } else if (event.complete) {
                    // message.completed holds the whole text. It also corrects a message that a turn ending
                    // closed early, but a replayed partial (below) never reopens one.
                    db.execute(
                        "UPDATE message SET text = ?, complete = 1, turn = COALESCE(turn, ?) WHERE bot = ? AND id = ? AND author = 'bot'",
                        cleaned(event.text), event.turnId, event.botId, event.messageId,
                    )
                } else {
                    db.execute(
                        "UPDATE message SET text = ?, turn = COALESCE(turn, ?) WHERE bot = ? AND id = ? AND author = 'bot' AND complete = 0",
                        cleaned(event.text), event.turnId, event.botId, event.messageId,
                    )
                }
            }
            is ConversationEvent.MessageDeleted ->
                db.execute("DELETE FROM message WHERE bot = ? AND id = ? AND author = 'bot'", event.botId, event.messageId)
            is ConversationEvent.TurnStarted -> setWorking(event.botId, true)
            is ConversationEvent.Working -> setWorking(event.botId, event.working)
            is ConversationEvent.TurnCompleted -> {
                setWorking(event.botId, false)
                // This turn is over: nothing more will stream into its messages. Another turn's messages,
                // which a replayed event of an earlier turn must not freeze, are left alone.
                if (event.turnId != null) {
                    db.execute(
                        "UPDATE message SET complete = 1 WHERE bot = ? AND author = 'bot' AND complete = 0 AND turn = ?",
                        event.botId, event.turnId,
                    )
                }
                val notice = when (event.outcome) {
                    "failure" -> "The turn failed."
                    "cancelled" -> "The turn was cancelled."
                    else -> null
                }
                if (notice != null) addNotice(event.botId, "turn:${event.turnId ?: event.seq}", notice, event.at.ifEmpty { clock() })
            }
            is ConversationEvent.StreamOpened, is ConversationEvent.Unknown -> Unit
        }
    }

    /**
     * The stream is open in [event]'s epoch. After a backend restart nothing will finish what was in
     * progress (the new process never heard of that turn), so the replies stay as far as they got, no
     * longer growing, with a note saying so, and the numbering starts again.
     */
    private fun opened(event: ConversationEvent.StreamOpened) {
        val cursor = readCursor(event.botId)
        if (event.restarted) {
            val unfinished = db.query(
                "SELECT 1 AS one FROM message WHERE bot = ? AND author = 'bot' AND complete = 0", event.botId,
            ).isNotEmpty()
            db.execute("UPDATE message SET complete = 1 WHERE bot = ? AND author = 'bot' AND complete = 0", event.botId)
            if (unfinished || readWorking(event.botId)) {
                addNotice(event.botId, "restart:${event.epoch}", "The backend restarted, so this reply was cut off.", clock())
            }
            setWorking(event.botId, false)
            saveCursor(event.botId, event.epoch, 0)
        } else if (event.epoch != null && cursor?.epoch != event.epoch) {
            saveCursor(event.botId, event.epoch, cursor?.seq ?: event.seq)
        }
    }

    /** Adds the app's own line to the conversation once: replaying the event that caused it adds nothing. */
    private fun addNotice(botId: String, id: String, text: String, at: String) {
        db.execute(
            "INSERT OR IGNORE INTO message (bot, id, author, text, complete, delivery, created_at) VALUES (?, ?, 'notice', ?, 1, 'sent', ?)",
            botId, id, text, at,
        )
    }

    /**
     * Merges one history page: messages the phone lacks are added in their place, a partial one is
     * completed, and Burooj's own message that the backend already has stops being pending. A page
     * never turns a complete message back into a partial one, whatever its age.
     */
    suspend fun apply(page: HistoryPage) = write {
        for (m in page.messages) merge(page.botId, m)
    }

    private fun merge(botId: String, m: HistoryMessage) {
        if (!exists(botId, m.messageId)) {
            insert(botId, m.messageId, if (m.fromBurooj) "burooj" else "bot", if (m.fromBurooj) m.text else cleaned(m.text), m.complete, m.createdAt, m.position)
            return
        }
        db.execute(
            "UPDATE message SET position = ?, created_at = CASE WHEN created_at = '' THEN ? ELSE created_at END WHERE bot = ? AND id = ?",
            m.position, m.createdAt, botId, m.messageId,
        )
        if (m.fromBurooj) {
            db.execute(
                "UPDATE message SET delivery = 'sent', error = NULL, created_at = ? WHERE bot = ? AND id = ? AND author = 'burooj'",
                m.createdAt, botId, m.messageId,
            )
        } else if (m.complete) {
            // The page holds the whole message, so it also corrects a copy that was closed early. A partial
            // page never changes what is stored: it can't reopen a complete message, and the stream is
            // newer than a partial page for one still being written.
            db.execute(
                "UPDATE message SET text = ?, complete = 1 WHERE bot = ? AND id = ? AND author = 'bot'",
                cleaned(m.text), botId, m.messageId,
            )
        }
    }

    private fun exists(botId: String, id: String) =
        db.query("SELECT 1 AS one FROM message WHERE bot = ? AND id = ?", botId, id).isNotEmpty()

    private fun insert(
        botId: String, id: String, author: String, text: String, complete: Boolean, createdAt: String, position: Long?,
        turn: String? = null,
    ) {
        db.execute(
            "INSERT INTO message (bot, id, author, text, complete, delivery, created_at, position, turn) VALUES (?, ?, ?, ?, ?, 'sent', ?, ?, ?)",
            botId, id, author, text, if (complete) 1 else 0, createdAt, position, turn,
        )
    }

    // Sync progress -------------------------------------------------------------------------------

    /** Where [botId]'s stream resumes, or null before it has ever connected. */
    suspend fun streamCursor(botId: String): StreamCursor? = withContext(io) { readCursor(botId) }

    private fun readCursor(botId: String): StreamCursor? =
        db.query("SELECT stream_epoch, stream_seq FROM sync_state WHERE bot = ?", botId).firstOrNull()?.let {
            (it["stream_seq"] as Long?)?.let { seq -> StreamCursor(it["stream_epoch"] as String?, seq) }
        }

    private fun saveCursor(botId: String, epoch: String?, seq: Long) {
        ensureStateRow(botId)
        db.execute("UPDATE sync_state SET stream_epoch = ?, stream_seq = ? WHERE bot = ?", epoch, seq, botId)
    }

    private fun readWorking(botId: String): Boolean =
        db.query("SELECT working FROM sync_state WHERE bot = ?", botId).firstOrNull()?.get("working") == 1L

    private fun setWorking(botId: String, working: Boolean) {
        ensureStateRow(botId)
        db.execute("UPDATE sync_state SET working = ? WHERE bot = ?", if (working) 1 else 0, botId)
    }

    private fun ensureStateRow(botId: String) =
        db.execute("INSERT OR IGNORE INTO sync_state (bot, at_start) VALUES (?, 0)", botId)

    suspend fun syncState(botId: String): SyncState = withContext(io) { readState(botId) }

    private fun readState(botId: String): SyncState =
        db.query("SELECT watermark, older_cursor, at_start FROM sync_state WHERE bot = ?", botId).firstOrNull()?.let {
            SyncState(it["watermark"] as Long?, it["older_cursor"] as Long?, it["at_start"] == 1L)
        } ?: SyncState()

    /** Saves how far history has been synced. Leaves the stream cursor alone: the two advance separately. */
    suspend fun saveSyncState(botId: String, state: SyncState) = write {
        ensureStateRow(botId)
        db.execute(
            "UPDATE sync_state SET watermark = ?, older_cursor = ?, at_start = ? WHERE bot = ?",
            state.watermark, state.olderCursor, if (state.atStart) 1 else 0, botId,
        )
    }

    companion object {
        private const val SCHEMA_VERSION = 1
        private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        /** The contract's time format: ISO 8601, UTC, always milliseconds, so it sorts as text. */
        fun nowIso(): String = FORMAT.format(Instant.now())
    }
}

/** Hermes Agent's streaming cursor never belongs in the stored text. */
private fun cleaned(text: String) = Transcript.cleanStreamingText(text)
