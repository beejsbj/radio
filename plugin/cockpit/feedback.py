"""The feedback intake (T-214): how calls felt, kept on bjslab for the agents tuning Radio.

Three kinds of record arrive from the phone, all as JSON:

- ``tap``: Burooj's "felt good" or "felt off" after a call, with that call's Feel settings.
- ``marker``: "Radio, that felt off", said during a call: the moment and the call's settings. Since
  T-394 a marker is **timing and settings only**: a transcript, which an app from before T-394 still
  sends, is checked and then dropped before anything is stored.
- ``timings``: each turn of a call's end-of-turn latency and time to first audio. Since T-310 a turn
  may also say what Burooj heard while he waited (the bot's start and end, the cues and progress, the
  reply's stalls and how it stopped) and why any of it is missing; a marker may say which turn it is
  about. Those fields are optional, so a record from an older app is still taken as it is.

**Words are opt-in, one mark at a time (T-394).** ``POST /feedback`` never keeps any: a marker's
``transcript`` and a tap's ``note`` are validated like every field, then discarded, so the stored
record cannot hold Burooj's words whatever an older app sends. Only ``POST /feedback/words`` keeps
them, for one marker already stored for the same device, and only the lines of the 30 seconds before
that marker. See docs/feedback-intake.md.

**No audio, ever.** The intake takes JSON only: a body of any type that can carry audio is refused
with 415 ``audio_refused``, and so is JSON with a field that would hold it, or a string that is not
words (a long run with no spaces, a ``data:`` URI). Every field is on an allowlist, so nothing else
can ride along. At most ``MAX_RECORDS_PER_DAY`` records are kept a day; past that the intake answers
429 ``too_many_records`` so a runaway sender can't fill bjslab's disk.

**A record id is stored once.** Sending it again with the same metadata from the same device is a
duplicate and changes nothing (the phone sends a record again when it didn't hear the answer). The
same id with different metadata, or from another device, is a 409: never an acknowledgement for a
record the intake does not hold.

**Burooj's words.** When words are kept, they are never logged (nothing here logs a body or a value
from one) and are kept only in the store: the marker's own file, mode 600, in folders of mode 700
under the plugin's data folder, deleted ``retention_days`` after the marker arrived (30 by default;
provisional, see docs/contract/v0.md). Attaching words does not move the file or restart its clock.

Nothing here imports Hermes Agent.
"""

from __future__ import annotations

import asyncio
import fcntl
import json
import logging
import math
import os
import re
import shutil
import time
from contextlib import contextmanager
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Iterator, Optional

from aiohttp import web

from . import contract, private

logger = logging.getLogger(__name__)

KINDS = ("tap", "marker", "timings")
FELT = ("good", "off")
SPEAKERS = ("burooj", "bot", "radio")
OUTCOMES = ("spoken", "unspoken", "no_answer", "call_ended")
# T-310: what a turn's wait may say, and a marker's moment.
WAIT_FROM = ("speech_end", "turn_end")
PLAYBACK_ENDS = ("finished", "stopped", "call_ended")
MEASURES = ("speech_end", "bot_start", "bot_done", "speak", "answer", "playback_end", "stalls")
CAUSES = ("not_reported", "no_answer", "unspoken", "call_ended")
DURINGS = ("waiting", "playing", "listening")
MODES = ("direct", "live")
MAX_CUES = 32
MAX_STALLS = 10_000

# T-394: the words a marker may be given, when Burooj says "include what we just said" for that mark: the
# lines of this long before it, the marker's own moment included. Provisional; the spec's 30 seconds.
WORDS_WINDOW_MS = 30_000
# What a record holds that Burooj said. Validated on arrival like any field, then never stored by ``save``.
WORD_FIELDS = ("transcript", "note")
# What the plugin adds to a stored record; the rest is what the phone sent.
_SERVER_FIELDS = frozenset({"contract", "device", "received_at", "words_received_at"}) | frozenset(WORD_FIELDS)

DEFAULT_RETENTION_DAYS = 30
MAX_RETENTION_DAYS = 365
MAX_BODY_BYTES = 64 * 1024
# Records stored per UTC day, all kinds together. A day of calls makes tens; 1,000 is a runaway.
# Provisional (T-214 round 2); at 64 KiB each that bounds a day at 64 MiB.
MAX_RECORDS_PER_DAY = 1_000
MAX_LINE_CHARS = 2_000
MAX_LINES = 60
MAX_TURNS = 500
MAX_NOTE_CHARS = 500
MAX_SETTINGS = 32
# A run this long with no whitespace is not something Burooj said: it may be encoded audio.
MAX_WORD_CHARS = 200

_RECORD_ID = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_WORDS_TMP = re.compile(r"\.[A-Za-z0-9_-]{8,64}\.words\.[1-9][0-9]*\.tmp")
_SETTING_KEY = re.compile(r"[a-z][a-z0-9_]{0,47}")
_SHORT_ID = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
# A cue's or a route's name: open, so a cue or an output a later ticket adds needs no change here.
_NAME = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
_NO_SPACE_RUN = re.compile(r"\S{%d,}" % MAX_WORD_CHARS)
# A data URI (RFC 2397): ``data:[type/subtype][;params],`` where a value or a word starts. Plain
# prose with "data:" or "metadata:" in it is words, not a URI.
_DATA_URI = re.compile(r"(?:^|[\s\"'(<\[])data:(?:[a-z0-9.+-]+/[a-z0-9.+-]+)?(?:;[^,\s]*)?,", re.IGNORECASE)
# Field names that would hold audio. A field named so is refused as audio, anywhere in the body,
# except the timings' own two inside a turn of ``turns``, which hold a number of milliseconds.
_AUDIO_FIELDS = re.compile(r"(audio|wav|pcm|mp3|ogg|opus|flac|recording|samples|waveform)", re.IGNORECASE)
_TIMING_FIELDS = frozenset({"first_audio_at_ms", "first_audio_ms"})
# Content types that are, or can carry, audio.
_AUDIO_TYPES = ("audio/", "video/", "multipart/", "application/octet-stream", "application/ogg")


class Refused(ValueError):
    """The record can't be taken. ``code`` and ``status`` are the contract's error; the message
    names the field, never its value."""

    def __init__(self, code: str, message: str, status: int):
        super().__init__(message)
        self.code = code
        self.status = status


def _bad(message: str) -> Refused:
    return Refused("bad_request", message, 400)


def _audio(message: str) -> Refused:
    return Refused("audio_refused", message, 415)


# Validation ------------------------------------------------------------------------------------


def _audio_anywhere(value: Any, path: str = "", *, turn: bool = False) -> None:
    """Refuse a body that holds audio under any name, at any depth, before anything else is read.
    ``turn`` is true only for an object directly inside the top-level ``turns`` list."""
    if isinstance(value, dict):
        for key, inner in value.items():
            exempt = turn and key in _TIMING_FIELDS
            if isinstance(key, str) and not exempt and _AUDIO_FIELDS.search(key):
                raise _audio(f"{path}{key}: the feedback intake never takes audio.")
            if path == "" and key == "turns" and isinstance(inner, list):
                for item in inner:
                    _audio_anywhere(item, "turns.", turn=True)
            else:
                _audio_anywhere(inner, f"{path}{key}.")
    elif isinstance(value, list):
        for inner in value:
            _audio_anywhere(inner, path)
    elif isinstance(value, str):
        if _DATA_URI.search(value) or _NO_SPACE_RUN.search(value):
            raise _audio(f"{path.rstrip('.') or 'a field'} holds something that isn't words; the feedback intake never takes audio.")


def _only(body: dict, allowed: set[str], where: str) -> None:
    extra = sorted(set(body) - allowed)
    if extra:
        raise _bad(f"{where} has fields the contract doesn't name: {', '.join(extra)}.")


def _int(value: Any, field: str, *, optional: bool = False) -> Optional[int]:
    if value is None and optional:
        return None
    if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= 7 * 24 * 3600 * 1000:
        raise _bad(f"{field} must be a whole number of milliseconds{' or null' if optional else ''}.")
    return value


def _signed_int(value: Any, field: str) -> Optional[int]:
    """A duration that may be null; never negative by more than clock noise allows."""
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, int) or not -60_000 <= value <= 7 * 24 * 3600 * 1000:
        raise _bad(f"{field} must be a whole number of milliseconds or null.")
    return value


def _id(value: Any, field: str) -> str:
    if not isinstance(value, str) or not _SHORT_ID.fullmatch(value):
        raise _bad(f"{field} must be 1-128 letters, digits or _.:- characters.")
    return value


def _when(value: Any, field: str) -> str:
    if not isinstance(value, str) or len(value) > 40:
        raise _bad(f"{field} must be an ISO 8601 time.")
    try:
        datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        raise _bad(f"{field} must be an ISO 8601 time.") from None
    return value


# Keep in sync with feelSettingsForFeedback and FeedbackQueueCodec. An arbitrary scalar
# is not safe metadata. In particular a word or sentence could be hidden in a "setting".
_CHOICES = {
    "voice_engine": ("kokoro", "supertonic"),
    "end_of_turn": ("turn_model", "pause"),
    "barge_in": ("duck_then_judge", "stop_at_once", "off"),
    "admission": ("isolated", "fast"),
    "without_judge": ("open", "name_only", "name_while_busy"),
    "mode": ("auto", "direct", "live"),
    "gate": ("conversation",),
}


def _settings(value: Any) -> dict[str, Any]:
    if not isinstance(value, dict) or not value or len(value) > MAX_SETTINGS:
        raise _bad(f"settings must be an object of 1-{MAX_SETTINGS} Feel settings.")
    kept = {}
    for key, setting in value.items():
        if key == "hands_free":
            valid = isinstance(setting, bool)
        elif key in ("pause_ms", "turn_model_max_pause_ms", "hold_on_max_ms"):
            valid = type(setting) is int and setting >= 0
        elif key in _CHOICES:
            valid = setting in _CHOICES[key]
        else:
            # v0 permits additional scalar switches. Neither the name nor the value
            # belongs in the record or the duplicate check until we know that switch.
            if not isinstance(key, str) or not _SETTING_KEY.fullmatch(key) or not (
                setting is None or isinstance(setting, (bool, int))
                or isinstance(setting, float) and math.isfinite(setting)
                or isinstance(setting, str) and len(setting) <= 64
            ):
                raise _bad("Invalid extension setting.")
            continue
        if not valid:
            raise _bad("Invalid Feel setting value.")
        kept[key] = setting
    if not kept:
        raise _bad("At least one recognized Feel setting is required.")
    return kept


def _speaker(value: Any) -> Any:
    # Older phones and stored marks called the Live speaker "hermes". Bot ids are independent.
    return "radio" if value == "hermes" else value


def _transcript(value: Any) -> list[dict[str, Any]]:
    if not isinstance(value, list) or len(value) > MAX_LINES:
        raise _bad(f"transcript must be a list of at most {MAX_LINES} lines.")
    lines = []
    for line in value:
        if not isinstance(line, dict):
            raise _bad("each transcript line must be an object.")
        _only(line, {"at_ms", "speaker", "bot", "text"}, "a transcript line")
        speaker = _speaker(line.get("speaker"))
        if speaker not in SPEAKERS:
            raise _bad(f"a transcript line's speaker must be one of {', '.join(SPEAKERS)}.")
        text = line.get("text")
        if not isinstance(text, str) or not text.strip() or len(text) > MAX_LINE_CHARS:
            raise _bad(f"a transcript line's text must be 1-{MAX_LINE_CHARS} characters.")
        bot = line.get("bot")
        if speaker == "bot":
            _id(bot, "a bot line's bot")
        elif bot is not None:
            raise _bad("only a bot line names a bot.")
        lines.append({"at_ms": _int(line.get("at_ms"), "a transcript line's at_ms"),
                      "speaker": speaker, "bot": bot, "text": text})
    return lines


def _one_of(value: Any, allowed: tuple[str, ...], field: str) -> Optional[str]:
    if value is not None and value not in allowed:
        raise _bad(f"{field} must be one of {', '.join(allowed)}, or null.")
    return value


def _name(value: Any, field: str) -> Optional[str]:
    # fullmatch: `$` also matches before a final newline, so match would take "speaker\n" (T-351).
    if value is not None and (not isinstance(value, str) or not _NAME.fullmatch(value)):
        raise _bad(f"{field} must be a snake_case name of at most 32 characters, or null.")
    return value


def _flag(value: Any, field: str) -> Optional[bool]:
    if value is not None and not isinstance(value, bool):
        raise _bad(f"{field} must be true, false or null.")
    return value


def _cues(value: Any) -> list[dict[str, Any]]:
    if not isinstance(value, list) or len(value) > MAX_CUES:
        raise _bad(f"a turn's cues must be a list of at most {MAX_CUES}.")
    cues = []
    for cue in value:
        if not isinstance(cue, dict):
            raise _bad("each cue must be an object.")
        _only(cue, {"cue", "asked_at_ms", "sounded_at_ms"}, "a cue")
        if cue.get("cue") is None:
            raise _bad("a cue must name its cue.")
        cues.append({"cue": _name(cue.get("cue"), "a cue's cue"),
                     "asked_at_ms": _int(cue.get("asked_at_ms"), "a cue's asked_at_ms"),
                     "sounded_at_ms": _int(cue.get("sounded_at_ms"), "a cue's sounded_at_ms", optional=True)})
    return cues


def _missing(value: Any) -> dict[str, str]:
    if not isinstance(value, dict):
        raise _bad("a turn's missing must be an object of measure to cause.")
    for measure, cause in value.items():
        if measure not in MEASURES:
            raise _bad(f"a missing measure must be one of {', '.join(MEASURES)}.")
        if cause not in CAUSES:
            raise _bad(f"a missing cause must be one of {', '.join(CAUSES)}.")
    return dict(value)


def _stalls(value: Any) -> Optional[int]:
    if value is not None and (isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= MAX_STALLS):
        raise _bad(f"stalls must be a whole number from 0 to {MAX_STALLS}, or null.")
    return value


# T-310's turn fields, each optional: a record from an older app has none, and is stored without them
# rather than with invented nulls.
_WAIT_FIELDS: dict[str, Callable[[Any], Any]] = {
    "bot_started_at_ms": lambda v: _int(v, "bot_started_at_ms", optional=True),
    "bot_done_at_ms": lambda v: _int(v, "bot_done_at_ms", optional=True),
    "speak_at_ms": lambda v: _int(v, "speak_at_ms", optional=True),
    "wait_from": lambda v: _one_of(v, WAIT_FROM, "wait_from"),
    "cues": _cues,
    "playback_ended_at_ms": lambda v: _int(v, "playback_ended_at_ms", optional=True),
    "playback_end": lambda v: _one_of(v, PLAYBACK_ENDS, "playback_end"),
    "stalls": _stalls,
    "stall_ms": lambda v: _int(v, "stall_ms", optional=True),
    "route": lambda v: _name(v, "route"),
    "locked": lambda v: _flag(v, "locked"),
    "missing": _missing,
}

# T-310's marker fields, each optional as above.
_MOMENT_FIELDS: dict[str, Callable[[Any], Any]] = {
    "turn_id": lambda v: None if v is None else _id(v, "turn_id"),
    "during": lambda v: _one_of(v, DURINGS, "during"),
    "mode": lambda v: _one_of(v, MODES, "mode"),
    "route": lambda v: _name(v, "route"),
    "locked": lambda v: _flag(v, "locked"),
}


def _turns(value: Any) -> list[dict[str, Any]]:
    if not isinstance(value, list) or len(value) > MAX_TURNS:
        raise _bad(f"turns must be a list of at most {MAX_TURNS} turns.")
    turns = []
    fields = {"turn_id", "bot", "speech_ended_at_ms", "turn_ended_at_ms", "sent_at_ms", "first_audio_at_ms",
              "end_of_turn_ms", "first_audio_ms", "outcome"}
    for turn in value:
        if not isinstance(turn, dict):
            raise _bad("each turn must be an object.")
        _only(turn, fields | set(_WAIT_FIELDS), "a turn")
        if turn.get("outcome") not in OUTCOMES:
            raise _bad(f"a turn's outcome must be one of {', '.join(OUTCOMES)}.")
        turns.append({
            "turn_id": _id(turn.get("turn_id"), "a turn's turn_id"),
            "bot": _id(turn.get("bot"), "a turn's bot"),
            "speech_ended_at_ms": _int(turn.get("speech_ended_at_ms"), "speech_ended_at_ms", optional=True),
            "turn_ended_at_ms": _int(turn.get("turn_ended_at_ms"), "turn_ended_at_ms"),
            "sent_at_ms": _int(turn.get("sent_at_ms"), "sent_at_ms"),
            "first_audio_at_ms": _int(turn.get("first_audio_at_ms"), "first_audio_at_ms", optional=True),
            "end_of_turn_ms": _signed_int(turn.get("end_of_turn_ms"), "end_of_turn_ms"),
            "first_audio_ms": _signed_int(turn.get("first_audio_ms"), "first_audio_ms"),
            "outcome": turn["outcome"],
            **{key: check(turn[key]) for key, check in _WAIT_FIELDS.items() if key in turn},
        })
    return turns


def _no_constant(name: str) -> Any:
    raise ValueError(f"{name} is not JSON")


def _finite(text: str) -> float:
    number = float(text)
    if not math.isfinite(number):
        raise ValueError("a number too large for JSON")
    return number


def parse(raw: bytes) -> Any:
    """The body as JSON, strictly: no NaN or Infinity (nor a number that overflows to it), and a
    body too deep or a number too long to read is bad JSON, not a crash. Raises Refused."""
    try:
        return json.loads(raw.decode("utf-8"), parse_constant=_no_constant, parse_float=_finite)
    except (ValueError, UnicodeDecodeError, RecursionError):
        # ValueError covers JSONDecodeError, NaN and Infinity, and an int past Python's digit limit.
        raise _bad("Body must be JSON.") from None


def validate(body: Any) -> dict[str, Any]:
    """The record to store, built only from fields the contract names. Raises Refused."""
    if not isinstance(body, dict):
        raise _bad("Body must be a JSON object.")
    _audio_anywhere(body)
    kind = body.get("kind")
    if kind not in KINDS:
        raise _bad(f"kind must be one of {', '.join(KINDS)}.")
    record_id = body.get("record_id")
    if not isinstance(record_id, str) or not _RECORD_ID.fullmatch(record_id):
        raise _bad("record_id must be 8-64 letters, digits, _ or -.")
    common = {"kind", "record_id", "call_id", "bot", "at", "settings"}
    record: dict[str, Any] = {
        "kind": kind,
        "record_id": record_id,
        "call_id": _id(body.get("call_id"), "call_id"),
        "bot": _id(body.get("bot"), "bot"),
        "at": _when(body.get("at"), "at"),
        "settings": _settings(body.get("settings")),
    }
    if kind == "tap":
        _only(body, common | {"felt", "note"}, "a tap")
        if body.get("felt") not in FELT:
            raise _bad("felt must be good or off.")
        record["felt"] = body["felt"]
        note = body.get("note")
        if note is not None:
            if not isinstance(note, str) or len(note) > MAX_NOTE_CHARS:
                raise _bad(f"note must be at most {MAX_NOTE_CHARS} characters.")
            record["note"] = note
    elif kind == "marker":
        _only(body, common | {"at_ms", "transcript"} | set(_MOMENT_FIELDS), "a marker")
        record["at_ms"] = _int(body.get("at_ms"), "at_ms")
        # An app before T-394 sends the transcript (a list, empty or not); a T-394 app may leave it out. Either
        # way it is checked here and dropped before it is stored (``without_words``).
        if "transcript" in body:
            record["transcript"] = _transcript(body["transcript"])
        record.update({key: check(body[key]) for key, check in _MOMENT_FIELDS.items() if key in body})
    else:
        _only(body, common | {"turns"}, "a timings record")
        record["turns"] = _turns(body.get("turns"))
    return record


def without_words(record: dict[str, Any]) -> dict[str, Any]:
    """``record`` as it may be stored by default: every field that holds what Burooj said removed."""
    kept = {key: value for key, value in record.items() if key not in WORD_FIELDS}
    kept["settings"] = _settings(record.get("settings"))
    return kept


def validate_words(body: Any) -> dict[str, Any]:
    """A ``POST /feedback/words`` body, checked: the marker it is for (``record_id``, ``call_id``, ``at_ms``)
    and the lines Burooj allowed for it. Raises Refused.

    Every line must be real words (non-empty, the same checks as any transcript line, no audio) and fall in
    the ``WORDS_WINDOW_MS`` before the marker, up to the marker itself. A line outside that is a 400 for the
    whole request, not a line quietly dropped: a sender that offers more than was allowed is a bug to hear
    about, and nothing it sent is kept."""
    if not isinstance(body, dict):
        raise _bad("Body must be a JSON object.")
    _audio_anywhere(body)
    _only(body, {"record_id", "call_id", "at_ms", "transcript"}, "a words request")
    record_id = body.get("record_id")
    if not isinstance(record_id, str) or not _RECORD_ID.fullmatch(record_id):
        raise _bad("record_id must be 8-64 letters, digits, _ or -.")
    at_ms = _int(body.get("at_ms"), "at_ms")
    lines = _transcript(body.get("transcript"))
    if not lines:
        raise _bad("transcript must hold at least one line; send nothing when there are no words to attach.")
    for line in lines:
        if not at_ms - WORDS_WINDOW_MS <= line["at_ms"] <= at_ms:
            raise _bad(f"every transcript line must fall in the {WORDS_WINDOW_MS // 1000} seconds before the marker.")
    return {"record_id": record_id, "call_id": _id(body.get("call_id"), "call_id"), "at_ms": at_ms,
            "transcript": lines}


def _canonical(value: Any) -> str:
    """One text for a value, so ``true`` and ``1`` (equal in Python) are told apart."""
    return json.dumps(value, ensure_ascii=False, sort_keys=True, allow_nan=False)


# The store ------------------------------------------------------------------------------------


class FeedbackStore:
    """One JSON file per record, ``<root>/<UTC day it arrived>/<record_id>.json``, mode 600 in
    folders of mode 700. A record id is stored once: sending it again changes nothing. Days older
    than ``retention_days`` are deleted whenever a record is stored, and when the store opens."""

    def __init__(self, root: Path, retention_days: int = DEFAULT_RETENTION_DAYS,
                 clock: Callable[[], float] = time.time, own_root: bool = True):
        self.root = Path(root)
        self.own_root = own_root  # False for a configured folder: its own mode is left as it is
        self.retention_days = retention_days
        self._clock = clock
        if not self.root.is_dir():
            return
        try:
            with self._locked():
                self.prune()
                self._discard_interrupted_attachments()
        except OSError as exc:
            logger.warning("cockpit: could not clean the feedback store: %s", exc.strerror)
        except Refused:
            logger.warning("cockpit: could not lock the feedback store for cleanup")

    def _discard_interrupted_attachments(self) -> None:
        """Only at startup under the writer lock. A live attachment cannot be between flush and replace."""
        for day in self.root.iterdir():
            try:
                if date.fromisoformat(day.name).isoformat() != day.name:
                    continue
            except ValueError:
                continue
            if day.is_symlink() or not day.is_dir():
                continue
            fd = os.open(day, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                with os.scandir(fd) as files:
                    for entry in files:
                        if _WORDS_TMP.fullmatch(entry.name) and entry.is_file(follow_symlinks=False):
                            os.unlink(entry.name, dir_fd=fd)
            finally:
                os.close(fd)

    def _now(self) -> datetime:
        return datetime.fromtimestamp(self._clock(), timezone.utc)

    def _ensure_root(self) -> None:
        private.make_dir(self.root)
        if self.own_root:
            private.tighten_dir(self.root)

    def find(self, record_id: str) -> Optional[Path]:
        if not self.root.is_dir():
            return None
        for day in self.root.iterdir():
            if day.is_symlink():
                continue
            candidate = day / f"{record_id}.json"
            if candidate.is_file() and not candidate.is_symlink():
                return candidate
        return None

    @contextmanager
    def _locked(self) -> Iterator[None]:
        """Serialize check and replace across gateway processes. Never write without the lock."""
        # The configured root may itself be a link. Lock its destination, leaving
        # its permissions alone. Day folders and entries below it never follow links.
        fd = os.open(self.root, os.O_RDONLY | os.O_DIRECTORY)
        try:
            try:
                fcntl.flock(fd, fcntl.LOCK_EX)
            except OSError:
                raise Refused("unavailable", "The feedback store is busy.", 503) from None
            yield
        finally:
            os.close(fd)

    @staticmethod
    def _write(path: Path, stored: dict[str, Any]) -> None:
        """Write ``stored`` to a new file at ``path``, mode 600, and flush it to disk. Created 600 (a umask can
        only narrow it); the fd is closed on every path and a failed write leaves no file."""
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            try:
                out = os.fdopen(fd, "w", encoding="utf-8")
            except BaseException:
                os.close(fd)
                raise
            with out:
                os.fchmod(out.fileno(), 0o600)
                json.dump(stored, out, ensure_ascii=False, sort_keys=True, allow_nan=False)
                out.write("\n")
                out.flush()
                os.fsync(out.fileno())
        except BaseException:
            path.unlink(missing_ok=True)
            raise

    @staticmethod
    def _read(path: Path) -> dict[str, Any]:
        """A stored record. One that can't be read is a 500: a retry must never be acknowledged against a
        record nobody could verify."""
        try:
            stored = json.loads(path.read_text("utf-8"))
        except (OSError, ValueError):
            stored = None
        if not isinstance(stored, dict):
            raise Refused("internal_error", "The stored record could not be read to check this request.", 500)
        # Compare a retry in today's vocabulary without rewriting the original attachment.
        if isinstance(stored.get("transcript"), list):
            for line in stored["transcript"]:
                if isinstance(line, dict) and "speaker" in line:
                    line["speaker"] = _speaker(line["speaker"])
        return stored

    def _same_record(self, path: Path, record: dict[str, Any], device_id: str) -> None:
        """Raise a 409 unless the record already stored at ``path`` is the one being sent again: the same
        metadata, from the same device. Words are not compared (they are never stored by default, and an
        opt-in's are its own). The message names no value."""
        stored = self._read(path)
        kept = {key: value for key, value in stored.items() if key not in _SERVER_FIELDS}
        if stored.get("device") != device_id or _canonical(without_words(kept)) != _canonical(record):
            raise Refused("idempotency_key_conflict",
                          "This record_id is already used for a different record, so nothing was stored.", 409)

    def save(self, record: dict[str, Any], device_id: str) -> tuple[Path, bool]:
        """Store ``record`` without Burooj's words; returns its file and whether it was there already.
        Raises Refused: 429 past ``MAX_RECORDS_PER_DAY`` records today; 409 when the id is already stored
        for a different record or another device (a retry of the same record is a duplicate, not a conflict).

        The words are dropped here, not in the caller, so no caller can store them by mistake. They are kept
        only by ``attach_words``."""
        record = without_words(record)
        self._ensure_root()
        with self._locked():
            self.prune()
            earlier = self.find(record["record_id"])
            if earlier is not None:
                self._same_record(earlier, record, device_id)
                return earlier, True
            now = self._now()
            day = self.root / now.strftime("%Y-%m-%d")
            private.make_dir(day)
            private.tighten_dir(day)
            if sum(1 for p in day.iterdir() if p.suffix == ".json") >= MAX_RECORDS_PER_DAY:
                raise Refused("too_many_records", f"The feedback intake keeps at most {MAX_RECORDS_PER_DAY} records a day.", 429)
            stored = {"contract": contract.CONTRACT_VERSION, **record, "device": device_id,
                      "received_at": now.isoformat(timespec="milliseconds").replace("+00:00", "Z")}
            final = day / f"{record['record_id']}.json"
            tmp = day / f".{record['record_id']}.{os.getpid()}.tmp"
            tmp.unlink(missing_ok=True)  # one left by a crash; we hold the lock, so nobody else is writing it
            self._write(tmp, stored)
            try:
                # link, not rename: a copy of the same record that got in some other way loses cleanly.
                os.link(tmp, final)
            except FileExistsError:
                self._same_record(final, record, device_id)
                return final, True
            finally:
                tmp.unlink(missing_ok=True)
            return final, False

    def attach_words(self, words: dict[str, Any], device_id: str) -> tuple[Path, bool]:
        """Give an already stored marker the words Burooj allowed for it (``validate_words``); returns its
        file and whether they were attached already. The marker's file is replaced whole in one step, in the
        folder of the day it arrived: nothing else in it changes, and its retention clock doesn't restart.

        Raises Refused: 404 ``unknown_record`` when there is no such marker for this device (another
        device's marker is answered the same, so its existence isn't told); 409 when the record is not a
        marker, or its call or moment differ, or other words are already attached. The same words again are
        a duplicate."""
        self._ensure_root()
        gone = Refused("unknown_record", "No marker with that record_id is stored for this device.", 404)
        with self._locked():
            self.prune()
            path = self.find(words["record_id"])
            if path is None:
                raise gone
            stored = self._read(path)
            if stored.get("device") != device_id:
                raise gone
            if (stored.get("record_id") != words["record_id"] or stored.get("kind") != "marker"
                    or stored.get("call_id") != words["call_id"]
                    or stored.get("at_ms") != words["at_ms"]):
                raise Refused("idempotency_key_conflict",
                              "That record_id is not the marker these words are for, so nothing was attached.", 409)
            earlier = stored.get("transcript")
            if earlier:
                if _canonical(earlier) == _canonical(words["transcript"]):
                    return path, True
                raise Refused("idempotency_key_conflict",
                              "This marker already has other words attached; they are never replaced.", 409)
            lines = words["transcript"]
            if len(lines) not in (1, 2) or lines[0]["speaker"] != "burooj":
                raise _bad("Only one exchange can be attached.")
            if len(lines) == 2:
                reply = lines[1]
                live = stored.get("mode") == "live"
                if (reply["at_ms"] < lines[0]["at_ms"] or reply["speaker"] != ("radio" if live else "bot")
                        or (not live and reply["bot"] != stored["bot"])):
                    raise _bad("The reply must match the marked conversation.")
            stored["transcript"] = lines
            stored["words_received_at"] = self._now().isoformat(timespec="milliseconds").replace("+00:00", "Z")
            tmp = path.parent / f".{words['record_id']}.words.{os.getpid()}.tmp"
            try:
                tmp.unlink(missing_ok=True)
                self._write(tmp, stored)
                os.replace(tmp, path)  # whole old file or whole new one, never half of either
            except FileNotFoundError:  # its day was pruned just now
                tmp.unlink(missing_ok=True)
                raise gone from None
            except BaseException:
                tmp.unlink(missing_ok=True)
                raise
            try:
                dir_fd = os.open(path.parent, os.O_RDONLY)
                try:
                    os.fsync(dir_fd)
                finally:
                    os.close(dir_fd)
            except OSError:
                pass  # best effort: the file itself is already flushed
            return path, False

    def prune(self) -> int:
        """Delete the days past the retention limit; returns how many. Only real folders named
        for a day are touched: a symlink, a file, or any other name is left alone."""
        if not self.root.is_dir():
            return 0
        cutoff = (self._now() - timedelta(days=self.retention_days)).strftime("%Y-%m-%d")
        removed = 0
        for day in self.root.iterdir():
            if not day.is_symlink() and day.is_dir() and re.fullmatch(r"\d{4}-\d{2}-\d{2}", day.name) and day.name < cutoff:
                shutil.rmtree(day, ignore_errors=True)
                removed += 1
        return removed


def retention_from_config(raw: Any) -> tuple[int, list[str]]:
    """``feedback_retention_days`` from the plugin's configuration, and any problem with it."""
    if raw is None:
        return DEFAULT_RETENTION_DAYS, []
    if isinstance(raw, bool) or not isinstance(raw, int) or not 1 <= raw <= MAX_RETENTION_DAYS:
        return DEFAULT_RETENTION_DAYS, [f"feedback_retention_days must be 1-{MAX_RETENTION_DAYS}; keeping {DEFAULT_RETENTION_DAYS}"]
    return raw, []


# The route ------------------------------------------------------------------------------------


def add_routes(app: web.Application, store: Optional[FeedbackStore], device_key: Any) -> None:
    """``POST /cockpit/v0/feedback`` and ``POST /cockpit/v0/feedback/words``, behind the device key like
    every route (the app's auth middleware). ``device_key`` is where that middleware leaves the verified
    device."""

    def _json(body: dict[str, Any], status: int) -> web.Response:
        return web.json_response(body, status=status)

    async def _body(request: web.Request) -> tuple[Optional[bytes], Optional[web.Response]]:
        """The request's raw JSON body, or the refusal to answer with."""
        if store is None:
            return None, _json(contract.error_body("not_found", "This backend keeps no feedback."), 404)
        content_type = (request.content_type or "").lower()
        if content_type.startswith(_AUDIO_TYPES):
            return None, _json(contract.error_body("audio_refused", "The feedback intake never takes audio."), 415)
        if content_type != "application/json":
            return None, _json(contract.error_body("bad_request", "Feedback is sent as application/json."), 400)
        if request.content_length is not None and request.content_length > MAX_BODY_BYTES:
            return None, _json(contract.error_body("too_long", f"Feedback is at most {MAX_BODY_BYTES} bytes."), 413)
        raw = await request.read()
        if len(raw) > MAX_BODY_BYTES:
            return None, _json(contract.error_body("too_long", f"Feedback is at most {MAX_BODY_BYTES} bytes."), 413)
        return raw, None

    async def post_feedback(request: web.Request) -> web.Response:
        raw, refusal = await _body(request)
        if refusal is not None:
            return refusal
        device = request[device_key]
        try:
            # Whatever words the body carried were checked by ``validate``; ``save`` drops them (T-394).
            record = validate(parse(raw))
            _path, duplicate = await asyncio.to_thread(store.save, record, device.device_id)
        except Refused as refused:
            return _json(contract.error_body(refused.code, str(refused)), refused.status)
        # The kind only: never a value from the record, which may hold Burooj's words.
        logger.info("cockpit: %s a %s feedback record", "already had" if duplicate else "stored", record["kind"])
        capability = {"accepts_words": True} if record["kind"] == "marker" else {}
        return _json({"contract": contract.CONTRACT_VERSION, "stored": True, **capability, "kind": record["kind"],
                      "record_id": record["record_id"], "duplicate": duplicate}, 200 if duplicate else 201)

    async def post_words(request: web.Request) -> web.Response:
        raw, refusal = await _body(request)
        if refusal is not None:
            return refusal
        device = request[device_key]
        try:
            words = validate_words(parse(raw))
            _path, duplicate = await asyncio.to_thread(store.attach_words, words, device.device_id)
        except Refused as refused:
            return _json(contract.error_body(refused.code, str(refused)), refused.status)
        logger.info("cockpit: %s words for a marker feedback record", "already had" if duplicate else "attached")
        return _json({"contract": contract.CONTRACT_VERSION, "stored": True, "kind": "marker",
                      "record_id": words["record_id"], "duplicate": duplicate, "words_attached": True},
                     200 if duplicate else 201)

    app.router.add_post(f"{contract.BASE_PATH}/feedback", post_feedback)
    app.router.add_post(f"{contract.BASE_PATH}/feedback/words", post_words)
