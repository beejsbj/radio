"""The durable log behind history pages and idempotent sends.

Bot messages the hub publishes pass through ``MessageLog.record``, which keeps one row
per message: Burooj's texts and each bot message (partial while it streams, final once
``message.completed`` arrives). The event stream stays the source of truth for what happens
*now*; this log is what a client that was offline, or never connected, reads to draw what
happened *before*. It is plain SQLite from the standard library in the plugin's data directory,
so it survives gateway restarts and needs nothing from Hermes Agent.

Hermes Agent runs every live bot on one asyncio event loop, so the log never touches the disk on
that loop. All of it runs on one worker thread, in the order it was asked: ``record`` only queues
a write (the loop does not wait for it), and the reads (``page``, ``user_text``) are awaited, so a
read always sees every write queued before it. Radio's own Live transcripts are committed as a
batch on that worker before the hub publishes them.

shortcut: the log starts empty, so Radio messages from before T-210, which exist only in Hermes Agent's
``cockpit`` sessions, are not in it and older pages stop where the log begins (docs/adr/0004). A one-time,
read-only import through the session modules Hermes Agent publishes to plugins
(``persistence.conversation.*``) would add them; it needs Hermes Agent's profile-scoped repositories and a
live gateway to try it against, so it is a follow-up (T-227) rather than code written blind.

``log_id`` names this log: it is made when the file is created, kept in the file, and sent with every
page (and ``/info``). Positions only mean something inside one log, so a client that sees the id change
(the file was deleted or restored from elsewhere, and numbering started over) must drop what it knows
about positions and sync again (T-229).

``position`` is the row's number in arrival order. It only grows, so a page boundary is stable
while the conversation continues, and it is what a client hands back as ``before``.
"""

from __future__ import annotations

import asyncio
import json
import logging
import sqlite3
import uuid
from concurrent.futures import Future, ThreadPoolExecutor
from pathlib import Path
from typing import Any, Optional, Union

from . import contract, private

logger = logging.getLogger(__name__)

DEFAULT_PAGE = 50
MAX_PAGE = 100
# SQLite integers are 64-bit; a position outside this range can't exist.
MAX_POSITION = 2**63 - 1

_SCHEMA = """
CREATE TABLE IF NOT EXISTS messages (
    position   INTEGER PRIMARY KEY AUTOINCREMENT,
    bot        TEXT    NOT NULL,
    message_id TEXT    NOT NULL,
    role       TEXT    NOT NULL,
    text       TEXT    NOT NULL,
    complete   INTEGER NOT NULL,
    created_at TEXT    NOT NULL,
    kind       TEXT    NOT NULL DEFAULT 'text',
    attachments TEXT   NOT NULL DEFAULT '[]',
    UNIQUE (bot, message_id)
);
CREATE INDEX IF NOT EXISTS messages_by_position ON messages (bot, position);
CREATE TABLE IF NOT EXISTS log_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
"""


def _add_column(db: sqlite3.Connection, name: str, definition: str) -> None:
    try:
        db.execute(f"ALTER TABLE messages ADD COLUMN {name} {definition}")
    except sqlite3.OperationalError as error:
        # The check before it and the ALTER are two steps: another plugin process starting at the same
        # moment can add the column between them (T-234). That outcome is the one we wanted; any
        # other failure is a real one and still raises.
        if "duplicate column name" not in str(error):
            raise


def _migrate(db: sqlite3.Connection) -> None:
    """Brings a database made by T-210's schema up to this one. It runs at every start, and a database
    that already has the column is left alone, so running it twice changes nothing, and so does running it in
    two processes at once. Existing rows take the default, 'text': plain messages. Nothing is copied or dropped."""
    columns = {row[1] for row in db.execute("PRAGMA table_info(messages)")}
    if "kind" not in columns:
        _add_column(db, "kind", "TEXT NOT NULL DEFAULT 'text'")
    # T-223: the attachments a user message carried, as the JSON the contract shows (id, name, type, size,
    # sha256). Existing rows have none.
    if "attachments" not in columns:
        _add_column(db, "attachments", "TEXT NOT NULL DEFAULT '[]'")


def _log_id(db: sqlite3.Connection, proposed: Optional[str]) -> str:
    """The id stored in this file, made on first use. A database from before T-229 gets one at its next start."""
    row = db.execute("SELECT value FROM log_meta WHERE key = 'log_id'").fetchone()
    if row:
        return row[0]
    # The read above and the insert are two steps: another plugin process starting at the same moment can store
    # an id between them (the first start after T-229 finds none in every existing file). The first insert
    # wins, the other is ignored, and both then serve the stored one (T-234's rule for concurrent starts).
    db.execute("INSERT OR IGNORE INTO log_meta (key, value) VALUES ('log_id', ?)", (proposed or uuid.uuid4().hex[:12],))
    db.commit()
    return db.execute("SELECT value FROM log_meta WHERE key = 'log_id'").fetchone()[0]


class TranscriptConflict(Exception):
    """This key already has different or incomplete lines in Radio's log."""


class MessageLog:
    """One bot's messages are every row with that ``bot``; Radio has one conversation per bot."""

    def __init__(self, path: Union[str, Path] = ":memory:", *, log_id: Optional[str] = None):
        """``log_id`` is for tests that need a recorded value: a file that already has an id keeps it."""
        on_disk = str(path) != ":memory:"
        if on_disk:
            # Message text: private to the gateway's user. SQLite gives its side files the database's mode.
            private.make_dir(Path(path).parent)
            private.make_file(path)
        self._db = sqlite3.connect(str(path), check_same_thread=False)
        self._db.execute("PRAGMA journal_mode=WAL")
        self._db.execute("PRAGMA synchronous=NORMAL")
        self._db.executescript(_SCHEMA)
        _migrate(self._db)
        self.log_id = _log_id(self._db, log_id)
        if on_disk:
            private.tighten_sqlite(path)  # a file that began 644, and any side file made before it was 600
        # Nothing finishes a reply the gateway was writing when it stopped: close it where it got to,
        # or history would show it as still streaming for ever. Preserve incomplete Radio lines.
        # Older gateways closed those too, so the flag alone cannot prove a complete batch.
        self._db.execute("UPDATE messages SET complete = 1 WHERE complete = 0 AND NOT (bot = ? AND kind = ?)",
                         (contract.RADIO_CONVERSATION, contract.LIVE_VOICE))
        self._db.commit()
        self._worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="cockpit-history")
        self._closed = False

    def close(self) -> None:
        """Finishes the queued writes, then closes the file. Blocks: call it off the event loop."""
        self._closed = True
        self._worker.shutdown(wait=True)
        self._db.close()

    # Writing: fed by EventHub.publish -------------------------------------------------------

    def record(self, event: dict[str, Any], key: Optional[str] = None) -> None:
        """Queues the event's write and returns at once; it never raises into the event stream. ``key`` is
        the conversation's key (``contract.stream_key``) when it isn't the bot's Radio conversation."""
        if self._closed:
            logger.warning("cockpit: history is closed; dropped a %s event", event.get("type"))
            return
        try:
            self._worker.submit(self._record, event, key).add_done_callback(_report_failure)
        except RuntimeError:
            # close() ran between the check above and this call, on another thread, and has shut the
            # worker down: the event is dropped the same way as one that arrived after close().
            logger.warning("cockpit: history closed while recording; dropped a %s event", event.get("type"))

    def _record(self, event: dict[str, Any], key: Optional[str] = None) -> None:
        kind, bot, data = event["type"], key or event["bot"], event.get("data") or {}
        message_id = data.get("message_id")
        if not message_id:
            return
        if kind == contract.MESSAGE_USER:
            # The first echo wins: a duplicate echo changes nothing.
            self._db.execute(
                "INSERT OR IGNORE INTO messages (bot, message_id, role, text, complete, created_at, kind, attachments) "
                "VALUES (?, ?, 'user', ?, 1, ?, ?, ?)",
                (bot, message_id, str(data.get("text", "")), event["at"],
                 str(data.get("kind") or contract.DEFAULT_MESSAGE_KIND),
                 json.dumps(data.get("attachments") or [], separators=(",", ":"))))
        elif kind in (contract.MESSAGE_DELTA, contract.MESSAGE_COMPLETED):
            complete = 1 if kind == contract.MESSAGE_COMPLETED else 0
            text = str(data.get("text", ""))
            # A late partial must not reopen a completed message, but a later complete copy replaces an
            # earlier one (Hermes Agent can complete a message twice), the rule the phone follows too.
            self._db.execute(
                "INSERT INTO messages (bot, message_id, role, text, complete, created_at, kind) "
                "VALUES (?, ?, 'assistant', ?, ?, ?, ?) "
                "ON CONFLICT (bot, message_id) DO UPDATE SET text = excluded.text, complete = excluded.complete, "
                "kind = excluded.kind "
                "WHERE messages.complete = 0 OR excluded.complete = 1",
                (bot, message_id, text, complete, event["at"],
                 str(data.get("kind") or contract.DEFAULT_MESSAGE_KIND)))
        elif kind == contract.MESSAGE_DELETED:
            self._db.execute("DELETE FROM messages WHERE bot = ? AND message_id = ?", (bot, message_id))
        else:
            return
        self._db.commit()

    async def append_transcript(self, ids: list[str], lines: list[tuple[str, str, str, str]]) -> bool:
        """Commit Radio's lines together. Return True only for an exact replay of a complete batch."""
        return await asyncio.get_running_loop().run_in_executor(self._worker, self._append_transcript, ids, lines)

    def _append_transcript(self, ids: list[str], lines: list[tuple[str, str, str, str]]) -> bool:
        radio = contract.RADIO_CONVERSATION
        expected = [(*line, 1, "[]") for line in lines]
        # The old writer left no record of how many lines it intended. Even a matching
        # single line could be the prefix of a longer exchange. Never backfill this marker.
        key = "radio_transcript:" + ids[0]
        count = str(len(expected))

        def marker():
            return self._db.execute("SELECT value FROM log_meta WHERE key = ?", (key,)).fetchone()

        def stored():
            # Check every legal suffix, including any beyond this request. IDs are literal,
            # even when a caller's key includes characters such as % or _.
            return self._db.execute(
                "SELECT message_id, role, text, kind, complete, attachments FROM messages "
                f"WHERE bot = ? AND message_id IN ({','.join('?' for _ in ids)}) ORDER BY position",
                (radio, *ids)).fetchall()

        with self._db:
            # Serialize the check with the insert even across two connections to the same log.
            self._db.execute("BEGIN IMMEDIATE")
            existing = stored()
            recorded = marker()
            if existing or recorded is not None:
                if recorded != (count,) or existing != expected:
                    raise TranscriptConflict
                return True
            at = contract.now_iso()
            self._db.executemany(
                "INSERT INTO messages (bot, created_at, message_id, role, text, kind, complete, attachments) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", ((radio, at, *row) for row in expected))
            self._db.execute("INSERT INTO log_meta (key, value) VALUES (?, ?)", (key, count))
            if marker() != (count,) or stored() != expected:
                raise sqlite3.IntegrityError("Incomplete Radio transcript")
        return False

    # Reading: history pages and idempotency --------------------------------------------------

    async def page(self, bot: str, *, before: Optional[int] = None, limit: int = DEFAULT_PAGE) -> dict[str, Any]:
        """The newest ``limit`` messages older than position ``before`` (oldest first), and the
        ``before`` that fetches the page after them, or None when nothing older remains."""
        return await self._read(self._page, bot, before, limit)

    async def user_message(self, bot: str, client_message_id: str) -> Optional[dict[str, Any]]:
        """What Burooj sent under this id, as ``{"text", "kind", "attachments"}``, or None if the bot never got one."""
        return await self._read(self._user_message, bot, client_message_id)

    async def has_message(self, bot: str, message_id: str) -> bool:
        """Whether the log holds a message with this id, from either side."""
        return await self._read(self._has_message, bot, message_id)

    def _has_message(self, bot: str, message_id: str) -> bool:
        return self._db.execute("SELECT 1 FROM messages WHERE bot = ? AND message_id = ?", (bot, message_id)).fetchone() is not None

    async def _read(self, fn, *args):
        return await asyncio.get_running_loop().run_in_executor(self._worker, fn, *args)

    def _page(self, bot: str, before: Optional[int], limit: int) -> dict[str, Any]:
        limit = max(1, min(int(limit), MAX_PAGE))
        rows = self._db.execute(
            "SELECT position, message_id, role, text, complete, created_at, kind, attachments FROM messages "
            "WHERE bot = ? AND (? IS NULL OR position < ?) ORDER BY position DESC LIMIT ?",
            (bot, before, before, limit + 1)).fetchall()
        more = len(rows) > limit
        rows = list(reversed(rows[:limit]))
        messages = [{
            "position": position,
            "message_id": message_id,
            # Burooj's messages are identified by the id his phone chose, so it is both.
            "client_message_id": message_id if role == "user" else None,
            "role": role,
            "text": text,
            "complete": bool(complete),
            "created_at": created_at,
            # As the stream sends it: Burooj's message is text, voice_turn or voice_message; a bot's is text, or
            # voice_reply (T-224) when it answers a voice message.
            "kind": kind,
            # T-223: what Burooj attached (a bot's message has none). Names only; the bytes are fetched
            # from the attachments route while they are kept.
            "attachments": json.loads(attachments),
        } for position, message_id, role, text, complete, created_at, kind, attachments in rows]
        return {"log_id": self.log_id, "messages": messages,
                "next_before": messages[0]["position"] if more and messages else None}

    def _user_message(self, bot: str, client_message_id: str) -> Optional[dict[str, Any]]:
        row = self._db.execute(
            "SELECT text, kind, attachments FROM messages WHERE bot = ? AND message_id = ? AND role = 'user'",
            (bot, client_message_id)).fetchone()
        return {"text": row[0], "kind": row[1], "attachments": json.loads(row[2])} if row else None


def _report_failure(future: "Future[None]") -> None:
    error = future.exception()
    if error is not None:
        logger.error("cockpit: could not write to history.db", exc_info=error)
