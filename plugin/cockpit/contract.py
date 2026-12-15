"""Contract v0 between Cockpit Radio and its backend: names and shapes only.

The prose version is docs/contract/v0.md. This module has no Hermes Agent imports, so the
contract tests can run without a Hermes Agent checkout.
"""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Any, Optional

CONTRACT_VERSION = "v0"
BASE_PATH = "/cockpit/v0"

# Event types a v0 stream can carry. Clients ignore types they do not know.
TURN_STARTED = "turn.started"
MESSAGE_USER = "message.user"
MESSAGE_DELTA = "message.delta"
MESSAGE_COMPLETED = "message.completed"
MESSAGE_DELETED = "message.deleted"
STATUS = "status"
TURN_COMPLETED = "turn.completed"
# T-222: what a bot is doing, and what it needs from Burooj. Additive: v0 clients ignore them.
TOOL_STARTED = "tool.started"
TOOL_COMPLETED = "tool.completed"
APPROVAL_REQUESTED = "approval.requested"
APPROVAL_RESOLVED = "approval.resolved"
QUESTION_ASKED = "question.asked"
QUESTION_ANSWERED = "question.answered"

EVENT_TYPES = (
    TURN_STARTED,
    MESSAGE_USER,
    MESSAGE_DELTA,
    MESSAGE_COMPLETED,
    MESSAGE_DELETED,
    STATUS,
    TURN_COMPLETED,
    TOOL_STARTED,
    TOOL_COMPLETED,
    APPROVAL_REQUESTED,
    APPROVAL_RESOLVED,
    QUESTION_ASKED,
    QUESTION_ANSWERED,
)

# How a card closed: Burooj (or another client) answered it, nobody did in time, or the bot's run
# went away first (interrupted, session reset).
CARD_OUTCOMES = ("answered", "expired", "withdrawn")

TURN_OUTCOMES = ("success", "failure", "cancelled")

# What a message to a bot is. ``text`` is typed. ``voice_turn`` is one of Burooj's turns in a call,
# recognised on the phone: it holds the transcript only, never audio, and reaches Hermes Agent as a
# voice message so spoken-turn plugins and ``auxiliary.voice_chat`` apply. ``voice_message`` (T-224)
# is a message Burooj recorded outside a call: the same, a transcript only, but it is answered in
# voice (``VOICE_REPLY``) and it can be sent while the bot is busy.
MESSAGE_KINDS = ("text", "voice_turn", "voice_message")
DEFAULT_MESSAGE_KIND = "text"
VOICE_TURN = "voice_turn"
VOICE_MESSAGE = "voice_message"
# What reaches Hermes Agent as a voice message: the transcript is all it ever gets of either.
SPOKEN_KINDS = (VOICE_TURN, VOICE_MESSAGE)

# T-311: how long a spoken turn's reply should be, for that turn only. A message without ``reply_length`` gets the
# usual short spoken style; typed text takes none.
REPLY_LONG = "long"
REPLY_SHORT = "short"
REPLY_LENGTHS = (REPLY_SHORT, REPLY_LONG)
# The kind of a bot's message that answers a voice message, on the stream, in history, and as the
# push's ``voice`` flag. A bot's other messages have no kind on the stream and read back as ``text``.
VOICE_REPLY = "voice_reply"
# T-225: a line the live voice said in a live call, kept in Radio's own conversation. It is no bot's words.
# Clients that don't know it show it as text.
LIVE_VOICE = "live_voice"
# T-225: the log key of Radio's own conversation, its live calls' transcripts (ADR 0004's log). Radio is the
# app, not a bot or a Hermes Agent profile, so no bot may take this id.
RADIO_CONVERSATION = "radio"

# The id the default profile is listed under. Hermes Agent's own api_server uses the same handle.
DEFAULT_PROFILE_BOT_ID = "hermes"

# T-268 (ADR 0006): a bot's Bot Chat, its Hermes Agent session titled exactly "Bot Chat", is one more
# conversation with that bot. Its routes are under ``/bots/{bot}/bot-chat``, and its stream's envelopes
# carry ``conversation``. Additive: a v0 client that knows nothing of it never asks for it.
BOT_CHAT = "bot-chat"
# T-268: the last event a Bot Chat stream sends when it can no longer serve its reader in order (a whole buffer
# behind, or resuming from a seq the buffer let go of). It carries no ``id:``: the client throws its ``after``
# away, reconnects without one, and reads history again. Only that stream resyncs; the epoch stays.
STREAM_RESYNC = "stream.resync"


def stream_key(bot_id: str, conversation: Optional[str] = None) -> str:
    """The key one conversation's stream and log rows are kept under: the bot's id for its Radio
    conversation, ``<bot>/<conversation>`` for another (a bot id never holds a slash)."""
    return f"{bot_id}/{conversation}" if conversation else bot_id


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def bot(
    bot_id: str,
    name: str,
    *,
    description: Optional[str] = None,
    color: Optional[str] = None,
    face_url: Optional[str] = None,
    is_default: bool = False,
    voice: Optional[dict[str, str]] = None,
) -> dict[str, Any]:
    """One entry of ``GET /bots``. ``face_url`` is the path of the bot's face on this same host
    (``/cockpit/v0/bots/<id>/face``), or None when it has none. ``voice`` names the bot's voice per
    speech engine (``{"kokoro": "af_bella", "supertonic": "F3"}``), or is None."""
    return {
        "id": bot_id,
        "name": name,
        "description": description,
        "color": color,
        "face_url": face_url,
        "is_default": is_default,
        "voice": dict(voice) if voice else None,
    }


def envelope(seq: int, event_type: str, bot_id: str, data: dict[str, Any], at: Optional[str] = None,
             conversation: Optional[str] = None) -> dict[str, Any]:
    """The JSON object carried in each server-sent event's ``data:`` line. ``conversation`` is set only
    for a conversation other than the bot's Radio one (T-268: ``bot-chat``)."""
    body = {
        "v": 0,
        "seq": seq,
        "type": event_type,
        "bot": bot_id,
        "at": at or now_iso(),
        "data": data,
    }
    if conversation:
        body["conversation"] = conversation
    return body


def error_body(code: str, message: str) -> dict[str, Any]:
    return {"error": {"code": code, "message": message}}


def appended_suffix(previous: str, current: str) -> Optional[str]:
    """The text appended to ``previous`` to make ``current``, or None when ``current`` is not an
    extension of ``previous`` (an edit rewrote earlier text). Clients always trust ``text``;
    ``delta`` is a convenience for clients that animate appends."""
    if current.startswith(previous):
        return current[len(previous):]
    return None
