package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.backend.AttachmentInfo
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.OutgoingAttachment
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.MessageAttachment
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.conversation.Transcript
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What a screen shows for one bot: its messages in order, and whether older ones can still be fetched. */
/** [synced]: a catch-up has answered for this bot at least once, so an empty [messages] means nothing was said. */
data class Conversation(val messages: List<ChatMessage> = emptyList(), val hasOlder: Boolean = false, val synced: Boolean = false)

/** A message Burooj sent that the backend hasn't accepted yet. */
data class PendingSend(
    val botId: String,
    val id: String,
    val text: String,
    val attachments: List<OutgoingAttachment> = emptyList(),
    /** True when a file this message was queued with is no longer on the phone, so it can never be delivered whole. */
    val missingAttachment: Boolean = false,
    /** `text`, or `voice_message` (T-224): the contract's kind, which the outbox sends it as. */
    val kind: String = ContractCodec.TEXT,
)

/**
 * A tap on a card that the backend hasn't taken yet: [answer] to the approval (or question) [id], or
 * for a multi-select question its [answers].
 */
data class PendingAnswer(val botId: String, val id: String, val approval: Boolean, val answer: String, val answers: List<String>? = null)

/**
 * How far a bot's conversation has been synced from history pages.
 *
 * [watermark] is the newest history position a catch-up has stored, so the next catch-up knows
 * where to stop. [olderCursor] is the `before` that fetches the next older page, and [atStart]
 * says the oldest message is already stored.
 */
data class SyncState(
    val watermark: Long? = null,
    val olderCursor: Long? = null,
    val atStart: Boolean = false,
    val gap: Gap? = null,
    val logId: String? = null,
)

/** Positions between [floor] and [cursor], both exclusive, that no page has covered yet. */
data class Gap(val floor: Long, val cursor: Long)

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
class ConversationStore private constructor(
    private val openDatabase: () -> SqlDatabase,
    private val io: CoroutineDispatcher,
    private val clock: () -> String,
) {
    /**
     * Around a database that is already open, with its tables made now. For tests, and for callers that
     * must hold an open database. The app builds the store with [opening] instead, so the database is
     * opened off the main thread.
     */
    constructor(
        db: SqlDatabase,
        io: CoroutineDispatcher = Dispatchers.IO,
        clock: () -> String = ::nowIso,
    ) : this({ db }, io, clock) {
        db.let { this.db } // make the tables now
    }

    /**
     * One lock for everything the store does with the database. [SqlDatabase] is a single connection and
     * leaves serialising to its callers, so reads wait for each other and for writes, not only writes for
     * writes. It also means a read sees a whole write or none of it (T-229).
     */
    private val lock = Mutex()
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val _voiceReplies = MutableSharedFlow<LiveVoiceReply>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Voice replies as the live stream finishes them (T-224), and only those: what catch-up, history and scrolling
     * back bring in is never announced here. The screen decides from this, and from the reply's time, whether one
     * plays by itself.
     */
    val liveVoiceReplies: SharedFlow<LiveVoiceReply> = _voiceReplies.asSharedFlow()

    /** Opened, with its tables made and migrated, on first use: always inside [read] or [write], on [io]. */
    private val db: SqlDatabase by lazy {
        openDatabase().also { createTables(it); migrate(it) }
    }

    private fun createTables(db: SqlDatabase) {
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
                kind       TEXT,                       -- null or 'text', 'voice_turn', 'tool', 'approval', 'question' (T-222)
                card       TEXT,                       -- a card's choices and command, as JSON
                answer     TEXT,                       -- the choice Burooj (or another client) gave a card
                answer_state TEXT,                     -- a card: null while open, then 'sending', 'sent', 'closed' or 'refused'
                PRIMARY KEY (bot, id)
            )""",
        )
        // What Burooj attached to a message (T-223). `path` is the phone's copy, kept only while the backend
        // hasn't the message; `remote_id` is the backend's name for it, once its echo or a history page says.
        db.execute(
            """CREATE TABLE IF NOT EXISTS attachment (
                bot        TEXT    NOT NULL,
                message_id TEXT    NOT NULL,
                idx        INTEGER NOT NULL,           -- the order they were attached in
                name       TEXT    NOT NULL,
                type       TEXT    NOT NULL,
                size       INTEGER NOT NULL,
                path       TEXT,
                remote_id  TEXT,
                PRIMARY KEY (bot, message_id, idx)
            )""",
        )
        // Voice replies the phone has already spoken, or told Burooj about by notification (T-224): so coming back to
        // the screen, or a restart, never speaks one again. Only ids, never words.
        db.execute(
            """CREATE TABLE IF NOT EXISTS heard_reply (
                bot TEXT NOT NULL, id TEXT NOT NULL,
                PRIMARY KEY (bot, id)
            )""",
        )
        db.execute(
            """CREATE TABLE IF NOT EXISTS bot (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, description TEXT, color TEXT, face_url TEXT,
                is_default INTEGER NOT NULL, sort INTEGER NOT NULL
            )""",
        )
        // How far Burooj has read each conversation (T-269): the newest bot-side time when he last had it open.
        db.execute("CREATE TABLE IF NOT EXISTS read_mark (bot TEXT PRIMARY KEY, read_at TEXT NOT NULL)")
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
    }

    /**
     * The schema is version 4. A database a development build of T-210 created (before the turn and
     * stream-cursor columns existed) has no version; it is brought up to 1 in place. Version 2 (T-222)
     * adds what a row is (`kind`) and a card's choices and answer; existing rows read as plain
     * messages. Version 3 (T-229) adds the gap cursor and the history log's id to the sync progress; a
     * database without them has no gap and no known log, which is what it was. Version 4 (T-269) adds
     * read marks: what was stored before the update counts as read, so an updated phone opens with no
     * unread badges, even before the bot list is fetched again. The next schema change adds a step here
     * keyed on the version, rather than dropping what is stored.
     */
    private fun migrate(db: SqlDatabase) {
        val version = db.query("PRAGMA user_version").single().values.single() as Long
        if (version >= SCHEMA_VERSION) return
        // One transaction: a migration cut short leaves the version unchanged and is redone whole.
        db.transaction {
            addColumnIfMissing(db, "message", "turn", "TEXT")
            addColumnIfMissing(db, "sync_state", "stream_epoch", "TEXT")
            addColumnIfMissing(db, "sync_state", "stream_seq", "INTEGER")
            addColumnIfMissing(db, "sync_state", "working", "INTEGER")
            addColumnIfMissing(db, "message", "kind", "TEXT")
            addColumnIfMissing(db, "message", "card", "TEXT")
            addColumnIfMissing(db, "message", "answer", "TEXT")
            addColumnIfMissing(db, "message", "answer_state", "TEXT")
            // Version 3 (T-229): where an interrupted catch-up left off, and which history log the positions belong to.
            addColumnIfMissing(db, "sync_state", "gap_floor", "INTEGER")
            addColumnIfMissing(db, "sync_state", "gap_cursor", "INTEGER")
            addColumnIfMissing(db, "sync_state", "log_id", "TEXT")
            if (version < 4) {
                // Version 4 (T-269): createTables made read_mark empty; mark each stored conversation read up to its newest reply.
                db.execute(
                    """INSERT OR IGNORE INTO read_mark (bot, read_at)
                       SELECT bot, COALESCE(MAX(CASE WHEN author = 'bot' THEN created_at END), '') FROM message GROUP BY bot""",
                )
                db.execute("INSERT OR IGNORE INTO read_mark (bot, read_at) SELECT id, '' FROM bot")
            }
            db.execute("PRAGMA user_version = $SCHEMA_VERSION")
        }
    }

    private fun addColumnIfMissing(db: SqlDatabase, table: String, column: String, type: String) {
        if (db.query("PRAGMA table_info($table)").none { it["name"] == column }) {
            db.execute("ALTER TABLE $table ADD COLUMN $column $type")
        }
    }

    // The bot list, so the first screen opens offline too ------------------------------------------

    /** The bots as the backend last listed them, in its order; empty before the first successful list. */
    suspend fun bots(): List<Bot> = read {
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

    /** [messageId] has been spoken, or announced by a notification, so nothing plays it by itself again. */
    suspend fun markHeard(botId: String, messageId: String) = write {
        db.execute("INSERT OR IGNORE INTO heard_reply (bot, id) VALUES (?, ?)", botId, messageId)
        // Only the newest are kept (by insertion order), so the list can't grow without end. A reply old enough to be
        // forgotten is long past the live-arrival window, and gets a play button, not an automatic play.
        db.execute(
            "DELETE FROM heard_reply WHERE bot = ? AND rowid NOT IN " +
                "(SELECT rowid FROM heard_reply WHERE bot = ? ORDER BY rowid DESC LIMIT $HEARD_PER_BOT)",
            botId, botId,
        )
    }

    suspend fun isHeard(botId: String, messageId: String): Boolean = read {
        db.query("SELECT 1 AS x FROM heard_reply WHERE bot = ? AND id = ?", botId, messageId).isNotEmpty()
    }

    suspend fun saveBots(bots: List<Bot>) = write {
        db.execute("DELETE FROM bot")
        bots.forEachIndexed { i, b ->
            db.execute(
                "INSERT INTO bot (id, name, description, color, face_url, is_default, sort) VALUES (?, ?, ?, ?, ?, ?, ?)",
                b.id, b.name, b.description, b.color, b.faceUrl, if (b.isDefault) 1 else 0, i,
            )
            // A bot the phone has never marked starts read (T-269): only what arrives from now on is new.
            if (db.query("SELECT 1 AS x FROM read_mark WHERE bot = ?", b.id).isEmpty()) markReadNow(b.id)
        }
    }

    // The bot list's line for each bot (T-269) -------------------------------------------------------

    /** Every listed bot's newest line, unread count and waiting card, at once and again after every change. */
    fun summaries(): Flow<Map<String, BotSummary>> =
        changed.onStart { emit(Unit) }
            .map { loadSummaries() }
            .distinctUntilChanged()

    /**
     * Burooj has read [botId]'s conversation up to its newest message. The mark is the newest stored time on
     * the bot's side, so it compares only with times the backend gave, never with the phone's clock.
     */
    suspend fun markRead(botId: String) = write { markReadNow(botId) }

    private fun markReadNow(botId: String) = db.execute(
        "INSERT OR REPLACE INTO read_mark (bot, read_at) VALUES (?, COALESCE((SELECT MAX(created_at) FROM message WHERE bot = ? AND author = 'bot'), ''))",
        botId, botId,
    )

    private suspend fun loadSummaries(): Map<String, BotSummary> = read {
        db.query("SELECT id FROM bot ORDER BY sort").associate { row ->
            val bot = row["id"] as String
            // The newest row a person would call a message: tool lines are the bot at work, not something it said.
            val last = db.query(
                """SELECT author, text, kind, created_at FROM message WHERE bot = ? AND author <> 'notice'
                   AND COALESCE(kind, 'text') <> '$KIND_TOOL' ORDER BY created_at DESC, rowid DESC LIMIT 1""",
                bot,
            ).firstOrNull()
            val unread = db.query(
                """SELECT COUNT(*) AS n FROM message WHERE bot = ? AND author = 'bot'
                   AND COALESCE(kind, 'text') IN ('text', '$KIND_VOICE_REPLY')
                   AND created_at > COALESCE((SELECT read_at FROM read_mark WHERE bot = ?), '')""",
                bot, bot,
            ).single()["n"] as Long
            val waiting = db.query(
                "SELECT 1 AS x FROM message WHERE bot = ? AND kind IN ('$KIND_APPROVAL', '$KIND_QUESTION') AND card IS NOT NULL AND answer_state IS NULL LIMIT 1",
                bot,
            ).isNotEmpty()
            bot to BotSummary(
                lastLine = last?.let { previewLine(it["text"] as String, it["kind"] as String?) },
                lastFromBurooj = last?.get("author") == "burooj",
                lastAt = last?.get("created_at") as String?,
                unread = unread.toInt(),
                needsYou = waiting,
            )
        }
    }

    /** Emits [botId]'s stored conversation at once, and again after every change to it. */
    fun conversation(botId: String): Flow<Conversation> =
        changed.onStart { emit(Unit) }
            .map { load(botId) }
            .distinctUntilChanged()

    private suspend fun load(botId: String): Conversation = read {
        val rows = db.query(
            """SELECT id, author, text, complete, delivery, error, kind, card, answer, answer_state, created_at, turn FROM message WHERE bot = ?
               ORDER BY (author = 'burooj' AND delivery <> 'sent'),
                        CASE WHEN author = 'burooj' AND delivery <> 'sent' THEN '' ELSE created_at END,
                        COALESCE(position, 9223372036854775807), rowid""",
            botId,
        )
        val attachments = loadAttachments(botId)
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
                kind = when (row["kind"]) {
                    KIND_VOICE_TURN -> MessageKind.VoiceTurn
                    KIND_VOICE_MESSAGE -> MessageKind.VoiceMessage
                    KIND_VOICE_REPLY -> MessageKind.VoiceReply
                    KIND_TOOL -> MessageKind.Tool
                    KIND_APPROVAL -> MessageKind.Approval
                    KIND_QUESTION -> MessageKind.Question
                    else -> MessageKind.Text
                },
                card = (row["card"] as String?)?.let { decodeCard(it, row["answer"] as String?, row["answer_state"] as String?) },
                problem = (row["error"] as? String)?.takeIf { row["delivery"] == "failed" },
                attachments = attachments[row["id"] as String].orEmpty(),
                at = row["created_at"] as String? ?: "",
                turn = row["turn"] as String?,
            )
        }
        val state = readState(botId)
        Conversation(messages, hasOlder = state.watermark != null && !state.atStart, synced = state.watermark != null || state.atStart)
    }

    private fun loadAttachments(botId: String): Map<String, List<MessageAttachment>> =
        db.query("SELECT message_id, idx, name, type, size, path, remote_id FROM attachment WHERE bot = ? ORDER BY message_id, idx", botId)
            .groupBy({ it["message_id"] as String }) {
                MessageAttachment(
                    name = it["name"] as String, type = it["type"] as String, size = it["size"] as Long,
                    remoteId = it["remote_id"] as String?, localPath = it["path"] as String?,
                    key = "$botId/${it["message_id"]}/${it["idx"]}",
                )
            }

    private suspend fun <T> write(body: () -> T): T {
        // The lock is taken on the worker, inside the hop: the unlock must not wait for a hop back to a busy caller (the main thread).
        val (result, released) = withContext(io) {
            val outcome = lock.withLock { db.transaction { body() to releaseDelivered() } }
            // The files go after the transaction that forgot them, and outside the lock: a crash in between leaves a
            // file with no row, which the next start sweeps (AttachmentFiles.sweep), never a row with no file.
            outcome.second.forEach { File(it).delete() }
            outcome
        }
        changed.tryEmit(Unit)
        return result
    }

    /**
     * Forgets the phone's copy of every attachment whose message the backend now has: the outbox needs the
     * file only until then (T-223). Returns the paths to delete. Runs inside [write]'s transaction.
     */
    private fun releaseDelivered(): List<String> {
        val paths = db.query(
            """SELECT a.path AS path FROM attachment a JOIN message m ON m.bot = a.bot AND m.id = a.message_id
               WHERE a.path IS NOT NULL AND m.delivery = 'sent'
               UNION
               SELECT a.path AS path FROM attachment a LEFT JOIN message m ON m.bot = a.bot AND m.id = a.message_id
               WHERE a.path IS NOT NULL AND m.id IS NULL""",
        ).map { it["path"] as String }
        paths.forEach { db.execute("UPDATE attachment SET path = NULL WHERE path = ?", it) }
        // A row whose message is gone (a discarded one) is forgotten whole: its name and size have nothing left to describe.
        db.execute("DELETE FROM attachment WHERE NOT EXISTS (SELECT 1 FROM message m WHERE m.bot = attachment.bot AND m.id = attachment.message_id)")
        return paths
    }

    /** Reads under the same lock as writes, and so never alongside another caller in the database. */
    private suspend fun <T> read(body: () -> T): T = withContext(io) { lock.withLock { body() } }

    /**
     * Every file the phone still holds for a message that hasn't been delivered; what a start-up sweep must keep.
     * Goes through [read], like every other read: on the worker, under the lock, and so it is what opens the database
     * the first time (T-229), never the caller's thread.
     */
    suspend fun heldAttachmentPaths(): Set<String> =
        read { db.query("SELECT path FROM attachment WHERE path IS NOT NULL").map { it["path"] as String }.toSet() }

    // Sending -------------------------------------------------------------------------------------

    /**
     * Shows Burooj's message at once, as pending, and keeps it until the backend accepts it. [kind] is the
     * contract's (T-224): `voice_message` for one he recorded, which the outbox sends as one and the screen
     * shows as spoken. Everything else is text. Whatever the kind, it waits its turn in the one queue.
     */
    suspend fun queueSend(
        botId: String, text: String, clientMessageId: String, attachments: List<StagedAttachment> = emptyList(),
        kind: String = ContractCodec.TEXT,
    ) = write {
        db.execute(
            "INSERT OR IGNORE INTO message (bot, id, author, text, complete, delivery, created_at, kind) VALUES (?, ?, 'burooj', ?, 1, 'sending', ?, ?)",
            botId, clientMessageId, text, clock(), userKind(kind),
        )
        attachments.forEachIndexed { i, a ->
            db.execute(
                "INSERT OR IGNORE INTO attachment (bot, message_id, idx, name, type, size, path) VALUES (?, ?, ?, ?, ?, ?, ?)",
                botId, clientMessageId, i, a.name, a.type, a.size, a.path,
            )
        }
    }

    /** The oldest message of [botId] still waiting to be accepted, or null. */
    suspend fun nextPending(botId: String): PendingSend? = read {
        db.query(
            "SELECT id, text, kind FROM message WHERE bot = ? AND author = 'burooj' AND delivery = 'sending' ORDER BY rowid LIMIT 1",
            botId,
        ).firstOrNull()?.let { row ->
            val id = row["id"] as String
            val held = db.query(
                "SELECT name, type, path FROM attachment WHERE bot = ? AND message_id = ? ORDER BY idx", botId, id,
            )
            val files = held.map { OutgoingAttachment(it["name"] as String, it["type"] as String, File((it["path"] as String?) ?: "")) }
            PendingSend(
                botId, id, row["text"] as String, files,
                missingAttachment = held.any { (it["path"] as String?).isNullOrEmpty() || !File(it["path"] as String).isFile },
                kind = if (row["kind"] == KIND_VOICE_MESSAGE) ContractCodec.VOICE_MESSAGE else ContractCodec.TEXT,
            )
        }
    }

    /** Bots with something waiting to be delivered: a message, or a tap on a card. */
    suspend fun botsWithPending(): List<String> = read {
        db.query(
            "SELECT DISTINCT bot FROM message WHERE (author = 'burooj' AND delivery = 'sending') OR answer_state = 'sending'",
        ).map { it["bot"] as String }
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

    /**
     * Burooj lets a message that was refused for good go (T-251): the message, its files (the same step that forgets a
     * delivered message's files deletes them, and the rows that named them), and a line in the conversation saying so. Only a message marked not sent
     * can be discarded; returns whether one was.
     */
    suspend fun discardFailed(botId: String, id: String): Boolean = write {
        val failed = db.query(
            "SELECT 1 AS one FROM message WHERE bot = ? AND id = ? AND author = 'burooj' AND delivery = 'failed'", botId, id,
        ).isNotEmpty()
        if (failed) {
            val files = db.query("SELECT 1 AS one FROM attachment WHERE bot = ? AND message_id = ?", botId, id).size
            db.execute("DELETE FROM message WHERE bot = ? AND id = ? AND author = 'burooj' AND delivery = 'failed'", botId, id)
            val what = when (files) { 0 -> ""; 1 -> ", with its file"; else -> ", with its files" }
            addNotice(botId, "discarded:$id", "A message that couldn't be sent was discarded$what.", clock())
        }
        failed
    }

    /** Puts a message marked not sent back in the queue (with its original id, so it still can't arrive twice). */
    suspend fun retry(botId: String, id: String) = write {
        db.execute(
            "UPDATE message SET delivery = 'sending', error = NULL WHERE bot = ? AND id = ? AND author = 'burooj' AND delivery = 'failed'",
            botId, id,
        )
    }

    // Cards (T-222) -------------------------------------------------------------------------------

    /**
     * Burooj tapped [choice] on the approval or question card [id]. The card shows it at once, as
     * sending, and the outbox delivers it. Only an open card takes a tap: a second tap, or one on a
     * card that has closed, changes nothing.
     */
    suspend fun answer(botId: String, id: String, choice: String) = write {
        db.execute(
            """UPDATE message SET answer = ?, answer_state = 'sending'
               WHERE bot = ? AND id = ? AND kind IN ('approval', 'question') AND answer_state IS NULL
               AND (card IS NULL OR card NOT LIKE '$MULTI_SELECT_LIKE')""",
            choice, botId, id,
        )
    }

    /**
     * Burooj chose [choices] on the multi-select question [id] and sent them, as one answer. Like
     * [answer]: only an open multi-select question of [botId]'s takes it.
     */
    suspend fun answerChoices(botId: String, id: String, choices: List<String>) = write {
        if (choices.isEmpty()) return@write
        db.execute(
            """UPDATE message SET answer = ?, answer_state = 'sending'
               WHERE bot = ? AND id = ? AND kind = 'question' AND answer_state IS NULL AND card LIKE '$MULTI_SELECT_LIKE'""",
            encodeAnswers(choices), botId, id,
        )
    }

    /** The oldest tap on [botId]'s cards still waiting to reach the backend, or null. */
    suspend fun nextPendingAnswer(botId: String): PendingAnswer? = read {
        db.query(
            "SELECT id, kind, card, answer FROM message WHERE bot = ? AND answer_state = 'sending' ORDER BY rowid LIMIT 1",
            botId,
        ).firstOrNull()?.let {
            val answer = it["answer"] as String
            val multi = (it["card"] as String?)?.let { card -> isMultiSelect(card) } == true
            PendingAnswer(
                botId, it["id"] as String, approval = it["kind"] == "approval",
                answer = answer, answers = if (multi) decodeAnswers(answer) else null,
            )
        }
    }

    /** The bot's run has the answer. A no-op if the stream already said so. */
    suspend fun markAnswerSent(botId: String, id: String) = write {
        db.execute("UPDATE message SET answer_state = 'sent' WHERE bot = ? AND id = ? AND answer_state = 'sending'", botId, id)
    }

    /** Hermes Agent wouldn't take the answer from Radio: the card stays open, for an answer given elsewhere. */
    suspend fun markAnswerRefused(botId: String, id: String) = write {
        db.execute("UPDATE message SET answer_state = 'refused' WHERE bot = ? AND id = ? AND answer_state = 'sending'", botId, id)
    }

    /** The card closed before the answer arrived (it expired, or was answered otherwise): no retry can help. */
    suspend fun markAnswerClosed(botId: String, id: String) = write {
        db.execute("UPDATE message SET answer_state = 'closed' WHERE bot = ? AND id = ? AND answer_state = 'sending'", botId, id)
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
        if (event is ConversationEvent.BotText && event.complete && event.kind == ContractCodec.VOICE_REPLY && event.text.isNotBlank()) {
            _voiceReplies.tryEmit(LiveVoiceReply(event.botId, event.messageId, event.text, event.at))
        }
    }

    private fun applyEvent(event: ConversationEvent) {
        when (event) {
            is ConversationEvent.UserMessage -> {
                val id = event.clientMessageId ?: event.messageId
                val at = event.at.ifEmpty { clock() }
                val kind = userKind(event.kind)
                mergeAttachments(event.botId, id, event.attachments)
                if (exists(event.botId, id)) {
                    // The backend has it: adopt its time, and stop treating it as pending.
                    db.execute(
                        "UPDATE message SET delivery = 'sent', error = NULL, created_at = ?, kind = COALESCE(kind, ?) WHERE bot = ? AND id = ? AND author = 'burooj'",
                        at, kind, event.botId, id,
                    )
                } else {
                    insert(event.botId, id, "burooj", event.text, complete = true, createdAt = at, position = null, kind = kind)
                }
            }
            is ConversationEvent.BotText -> {
                val at = event.at.ifEmpty { clock() }
                // A reply to a voice message says so (T-224), on every event of the message.
                val kind = replyKind(event.kind)
                if (!exists(event.botId, event.messageId)) {
                    insert(event.botId, event.messageId, "bot", cleaned(event.text), event.complete, at, null, turn = event.turnId, kind = kind)
                } else if (event.complete) {
                    // message.completed holds the whole text. It also corrects a message that a turn ending
                    // closed early, but a replayed partial (below) never reopens one.
                    db.execute(
                        "UPDATE message SET text = ?, complete = 1, turn = COALESCE(turn, ?), kind = COALESCE(kind, ?) WHERE bot = ? AND id = ? AND author = 'bot'",
                        cleaned(event.text), event.turnId, kind, event.botId, event.messageId,
                    )
                } else {
                    db.execute(
                        "UPDATE message SET text = ?, turn = COALESCE(turn, ?), kind = COALESCE(kind, ?) WHERE bot = ? AND id = ? AND author = 'bot' AND complete = 0",
                        cleaned(event.text), event.turnId, kind, event.botId, event.messageId,
                    )
                }
            }
            is ConversationEvent.MessageDeleted ->
                db.execute("DELETE FROM message WHERE bot = ? AND id = ? AND author = 'bot'", event.botId, event.messageId)
            is ConversationEvent.TurnStarted -> {
                setWorking(event.botId, true)
                linkTurn(event.botId, event.clientMessageId, event.turnId)
            }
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
                // turn.completed names the message again, for a phone that missed turn.started.
                if (event.turnId != null) linkTurn(event.botId, event.clientMessageId, event.turnId)
                if (notice != null) addNotice(event.botId, "turn:${event.turnId ?: event.seq}", notice, event.at.ifEmpty { clock() }, turn = event.turnId)
            }
            // The "working" line: one row per tool, still working until the tool (or its turn) ends.
            is ConversationEvent.ToolStarted -> if (!exists(event.botId, event.toolId)) {
                insert(event.botId, event.toolId, "bot", event.label, complete = false, createdAt = event.at.ifEmpty { clock() },
                    position = null, turn = event.turnId, kind = KIND_TOOL)
            }
            is ConversationEvent.ToolCompleted ->
                db.execute("UPDATE message SET complete = 1 WHERE bot = ? AND id = ? AND kind = '$KIND_TOOL'", event.botId, event.toolId)
            is ConversationEvent.ApprovalRequested -> if (!exists(event.botId, event.approvalId)) {
                insert(event.botId, event.approvalId, "bot", event.text, complete = true, createdAt = event.at.ifEmpty { clock() },
                    position = null, turn = event.turnId, kind = KIND_APPROVAL, card = encodeCard(event.choices, event.command))
            }
            is ConversationEvent.ApprovalResolved -> resolveCard(event.botId, event.approvalId, event.choice, event.outcome)
            is ConversationEvent.QuestionAsked -> if (!exists(event.botId, event.questionId)) {
                insert(event.botId, event.questionId, "bot", event.text, complete = true, createdAt = event.at.ifEmpty { clock() },
                    position = null, turn = event.turnId, kind = KIND_QUESTION,
                    card = encodeCard(event.choices.map { CardChoice(it, it) }, null, multiSelect = event.multiSelect))
            }
            is ConversationEvent.QuestionAnswered ->
                resolveCard(event.botId, event.questionId, event.answers?.let { encodeAnswers(it) } ?: event.answer, event.outcome)
            is ConversationEvent.StreamOpened, is ConversationEvent.Unknown -> Unit
        }
    }

    /**
     * A card closed: answered (with [answer], or by another client without saying which), or not
     * ([outcome]). Answered without saying which keeps Burooj's answer only if the run took it; a tap
     * still on its way when someone else answered was not the answer.
     */
    private fun resolveCard(botId: String, id: String, answer: String?, outcome: String) {
        if (outcome == "answered") {
            db.execute(
                """UPDATE message SET answer = CASE WHEN ? IS NOT NULL THEN ? WHEN answer_state = 'sent' THEN answer ELSE NULL END,
                   answer_state = 'sent' WHERE bot = ? AND id = ? AND kind IN ('approval', 'question')""",
                answer, answer, botId, id,
            )
        } else {
            // Expired or withdrawn: a tap still on its way can't help any more. An answer that landed stays.
            // A refused answer never left, so the card closed without one (T-222 review).
            db.execute(
                """UPDATE message SET answer = CASE WHEN answer_state = 'refused' THEN NULL ELSE answer END, answer_state = 'closed'
                   WHERE bot = ? AND id = ? AND kind IN ('approval', 'question') AND (answer_state IS NULL OR answer_state <> 'sent')""",
                botId, id,
            )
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
            // The runs waiting on open cards ended with the old process; a tap would find nothing to answer.
            db.execute(
                "UPDATE message SET answer = NULL, answer_state = 'closed' WHERE bot = ? AND kind IN ('approval', 'question') AND (answer_state IS NULL OR answer_state = 'refused')",
                event.botId,
            )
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
    private fun addNotice(botId: String, id: String, text: String, at: String, turn: String? = null) {
        db.execute(
            "INSERT OR IGNORE INTO message (bot, id, author, text, complete, delivery, created_at, turn) VALUES (?, ?, 'notice', ?, 1, 'sent', ?, ?)",
            botId, id, text, at, turn,
        )
    }

    /** Marks Burooj's message [clientMessageId] as the one turn [turnId] ran for, so a failed turn knows its question. */
    private fun linkTurn(botId: String, clientMessageId: String?, turnId: String) {
        if (clientMessageId == null || turnId.isEmpty()) return
        db.execute("UPDATE message SET turn = ? WHERE bot = ? AND id = ? AND author = 'burooj'", turnId, botId, clientMessageId)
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
        val kind = if (m.fromBurooj) userKind(m.kind) else replyKind(m.kind)
        if (m.fromBurooj) mergeAttachments(botId, m.messageId, m.attachments)
        if (!exists(botId, m.messageId)) {
            insert(botId, m.messageId, if (m.fromBurooj) "burooj" else "bot", if (m.fromBurooj) m.text else cleaned(m.text), m.complete, m.createdAt, m.position,
                kind = kind)
            return
        }
        db.execute(
            "UPDATE message SET position = ?, created_at = CASE WHEN created_at = '' THEN ? ELSE created_at END, kind = COALESCE(kind, ?) WHERE bot = ? AND id = ?",
            m.position, m.createdAt, kind, botId, m.messageId,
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

    /**
     * The backend says what a message of Burooj's carried. Each one, in order, takes the backend's id (and its
     * name, type and size, which are what it actually kept); a message sent from somewhere else has no row yet,
     * so it gets one, with no local file.
     */
    private fun mergeAttachments(botId: String, messageId: String, told: List<AttachmentInfo>) {
        told.forEachIndexed { i, a ->
            val known = db.query("SELECT 1 AS one FROM attachment WHERE bot = ? AND message_id = ? AND idx = ?", botId, messageId, i)
            if (known.isEmpty()) {
                db.execute(
                    "INSERT INTO attachment (bot, message_id, idx, name, type, size, path, remote_id) VALUES (?, ?, ?, ?, ?, ?, NULL, ?)",
                    botId, messageId, i, a.name, a.type, a.size, a.id,
                )
            } else {
                db.execute(
                    "UPDATE attachment SET remote_id = ?, name = ?, type = ?, size = ? WHERE bot = ? AND message_id = ? AND idx = ?",
                    a.id, a.name, a.type, a.size, botId, messageId, i,
                )
            }
        }
    }

    private fun exists(botId: String, id: String) =
        db.query("SELECT 1 AS one FROM message WHERE bot = ? AND id = ?", botId, id).isNotEmpty()

    private fun insert(
        botId: String, id: String, author: String, text: String, complete: Boolean, createdAt: String, position: Long?,
        turn: String? = null, kind: String? = null, card: String? = null,
    ) {
        db.execute(
            "INSERT INTO message (bot, id, author, text, complete, delivery, created_at, position, turn, kind, card) VALUES (?, ?, ?, ?, ?, 'sent', ?, ?, ?, ?, ?)",
            botId, id, author, text, if (complete) 1 else 0, createdAt, position, turn, kind, card,
        )
    }

    // Sync progress -------------------------------------------------------------------------------

    /** Where [botId]'s stream resumes, or null before it has ever connected. */
    suspend fun streamCursor(botId: String): StreamCursor? = read { readCursor(botId) }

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

    suspend fun syncState(botId: String): SyncState = read { readState(botId) }

    private fun readState(botId: String): SyncState =
        db.query("SELECT watermark, older_cursor, at_start, gap_floor, gap_cursor, log_id FROM sync_state WHERE bot = ?", botId).firstOrNull()?.let {
            val floor = it["gap_floor"] as Long?
            val cursor = it["gap_cursor"] as Long?
            SyncState(
                watermark = it["watermark"] as Long?,
                olderCursor = it["older_cursor"] as Long?,
                atStart = it["at_start"] == 1L,
                gap = if (floor != null && cursor != null) Gap(floor, cursor) else null,
                logId = it["log_id"] as String?,
            )
        } ?: SyncState()

    private fun writeState(botId: String, state: SyncState) {
        ensureStateRow(botId)
        db.execute(
            "UPDATE sync_state SET watermark = ?, older_cursor = ?, at_start = ?, gap_floor = ?, gap_cursor = ?, log_id = ? WHERE bot = ?",
            state.watermark, state.olderCursor, if (state.atStart) 1 else 0, state.gap?.floor, state.gap?.cursor, state.logId, botId,
        )
    }

    /** Saves how far history has been synced. Leaves the stream cursor alone: the two advance separately. */
    suspend fun saveSyncState(botId: String, state: SyncState) = write { writeState(botId, state) }

    /**
     * Merges [page] and saves the sync progress that goes with it in one step, so a walk that is cut off
     * at any moment has either stored the page and its progress or neither: a page is never stored whose
     * progress would be forgotten, nor progress claimed for a page that was not stored.
     */
    suspend fun apply(page: HistoryPage, progress: SyncState) = write {
        for (m in page.messages) merge(page.botId, m)
        writeState(page.botId, progress)
    }

    /**
     * The backend's history log is not the one this phone synced from (it was made afresh: see
     * `HistoryPage.logId`), so the positions held mean nothing. They are forgotten, and so is the progress
     * made through them, and the log's id is kept. The messages themselves stay: they are the phone's
     * copy, and merge by id with whatever the new log holds.
     */
    suspend fun forgetHistoryPositions(botId: String, logId: String?) = write {
        db.execute("UPDATE message SET position = NULL WHERE bot = ?", botId)
        writeState(botId, SyncState(logId = logId))
    }

    companion object {
        /**
         * A store whose database is opened by [open] the first time anything needs it, on [io]: building
         * the store, which the app does on the main thread, touches no disk (T-229).
         */
        fun opening(open: () -> SqlDatabase, io: CoroutineDispatcher = Dispatchers.IO, clock: () -> String = ::nowIso) =
            ConversationStore(open, io, clock)

        private const val KIND_VOICE_TURN = "voice_turn"
        private const val KIND_VOICE_MESSAGE = "voice_message"
        private const val KIND_VOICE_REPLY = "voice_reply"
        private const val KIND_TOOL = "tool"
        private const val KIND_APPROVAL = "approval"
        private const val KIND_QUESTION = "question"

        /** What a message from Burooj is: null for plain text, so rows from before T-222 read the same. */
        private fun userKind(kind: String): String? = when (kind) {
            ContractCodec.VOICE_TURN -> KIND_VOICE_TURN
            ContractCodec.VOICE_MESSAGE -> KIND_VOICE_MESSAGE
            else -> null
        }

        /** What a bot's message is: null for plain text, `voice_reply` when it answers a voice message (T-224). */
        private fun replyKind(kind: String): String? = if (kind == ContractCodec.VOICE_REPLY) KIND_VOICE_REPLY else null

        private fun encodeCard(choices: List<CardChoice>, command: String?, multiSelect: Boolean = false): String = buildJsonObject {
            put("choices", JsonArray(choices.map { c ->
                buildJsonObject { put("choice", c.choice); put("label", c.label); put("style", c.style) }
            }))
            if (command != null) put("command", command)
            if (multiSelect) put("multi_select", true)
        }.toString()

        /** How a multi-select card's JSON reads in SQL (encodeCard writes it compactly, so this is exact). */
        private const val MULTI_SELECT_LIKE = "%\"multi_select\":true%"

        private fun isMultiSelect(cardJson: String): Boolean =
            Json.parseToJsonElement(cardJson).jsonObject["multi_select"]?.jsonPrimitive?.booleanOrNull == true

        /** A multi-select answer as stored: a JSON array of the chosen labels, as Hermes Agent's clarify tool reads it. */
        private fun encodeAnswers(answers: List<String>): String = JsonArray(answers.map { JsonPrimitive(it) }).toString()

        private fun decodeAnswers(stored: String): List<String> =
            runCatching { Json.parseToJsonElement(stored).jsonArray.map { it.jsonPrimitive.content } }.getOrElse { listOf(stored) }

        private fun decodeCard(json: String, answer: String?, answerState: String?): Card {
            val o = Json.parseToJsonElement(json).jsonObject
            val multi = o["multi_select"]?.jsonPrimitive?.booleanOrNull == true
            val answers = if (multi && answer != null) decodeAnswers(answer) else emptyList()
            return Card(
                choices = o["choices"]?.jsonArray.orEmpty().map { c ->
                    val e = c.jsonObject
                    CardChoice(e["choice"]!!.jsonPrimitive.content, e["label"]?.jsonPrimitive?.content ?: "", e["style"]?.jsonPrimitive?.content ?: "")
                },
                state = when (answerState) {
                    "sending" -> CardState.Sending
                    "sent" -> CardState.Answered
                    "closed" -> CardState.Closed
                    "refused" -> CardState.Refused
                    else -> CardState.Open
                },
                answer = if (multi && answer != null) answers.joinToString(", ") else answer,
                command = o["command"]?.jsonPrimitive?.content,
                multiSelect = multi,
                answers = answers,
            )
        }

        private const val SCHEMA_VERSION = 4

        /** How many heard voice replies are remembered for each bot; older ones are forgotten. */
        const val HEARD_PER_BOT = 500
        private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        /** The contract's time format: ISO 8601, UTC, always milliseconds, so it sorts as text. */
        fun nowIso(): String = FORMAT.format(Instant.now())
    }
}

/** Hermes Agent's streaming cursor never belongs in the stored text. */
private fun cleaned(text: String) = Transcript.cleanStreamingText(text)

/**
 * One bot's line in the bot list (T-269): the newest thing said ([lastLine], plain text, one line), whether
 * Burooj said it, when ([lastAt], the stored time), how many of the bot's messages he hasn't read, and
 * whether an approval or question is waiting for him.
 */
data class BotSummary(
    val lastLine: String? = null,
    val lastFromBurooj: Boolean = false,
    val lastAt: String? = null,
    val unread: Int = 0,
    val needsYou: Boolean = false,
)

/** A voice reply the live stream has just finished (T-224): [at] is the plugin's time for it, ISO-8601. */
data class LiveVoiceReply(val botId: String, val messageId: String, val text: String, val at: String)

/**
 * A message as one plain line for the bot list (T-269): its first line that says something, without the
 * Markdown marks around it. Cards and voice rows say what they are.
 */
internal fun previewLine(text: String, kind: String?): String {
    val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("```") && !it.matches(Regex("^[-*_|: ]{3,}$")) }
        ?: return when (kind) {
            "approval" -> "Asked for approval"
            "question" -> "Asked a question"
            else -> "Sent a file"
        }
    val plain = line
        .replace(Regex("^#{1,6}\\s+"), "")
        .replace(Regex("^>\\s*"), "")
        .replace(Regex("^([-*+]|\\d+[.)])\\s+"), "")
        .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        .replace(Regex("[*_`~]{1,3}"), "")
        .trim()
    return when (kind) {
        "approval" -> "Needs approval: $plain"
        "voice_turn" -> "In a call: $plain"
        else -> plain
    }
}
