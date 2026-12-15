"""The feedback intake (T-214): how calls felt, kept on bjslab for the agents tuning Radio.

Three kinds of record arrive from the phone, all as JSON:

- ``tap``: Burooj's "felt good" or "felt off" after a call, with that call's Feel settings.
- ``marker``: "Radio, that felt off", said during a call: the moment, the call's settings, and the
  transcript of the 30 seconds before it.
- ``timings``: each turn of a call's end-of-turn latency and time to first audio. Since T-310 a turn
  may also say what Burooj heard while he waited (the bot's start and end, the cues and progress, the
  reply's stalls and how it stopped) and why any of it is missing; a marker may say which turn it is
  about. Those fields are optional, so a record from an older app is still taken as it is.

**No audio, ever.** The intake takes JSON only: a body of any type that can carry audio is refused
with 415 ``audio_refused``, and so is JSON with a field that would hold it, or a string that is not
words (a long run with no spaces, a ``data:`` URI). Every field is on an allowlist, so nothing else
can ride along. At most ``MAX_RECORDS_PER_DAY`` records are kept a day; past that the intake answers
429 ``too_many_records`` so a runaway sender can't fill bjslab's disk.

**Burooj's words.** A marker's transcript is what he said. It is never logged (nothing here logs a
body or a value from one) and is kept only in the store: one file per record, mode 600, in folders
of mode 700 under the plugin's data folder, deleted ``retention_days`` after it arrived (30 by
default; provisional, see docs/contract/v0.md).

Nothing here imports Hermes Agent.
"""

from __future__ import annotations

import json
import logging
import math
import os
import re
import shutil
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Optional

from aiohttp import web

from . import contract, private

logger = logging.getLogger(__name__)

KINDS = ("tap", "marker", "timings")
FELT = ("good", "off")
SPEAKERS = ("burooj", "bot", "hermes")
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
MAX_SETTING_CHARS = 64
# A run this long with no whitespace is not something Burooj said: it may be encoded audio.
MAX_WORD_CHARS = 200

_RECORD_ID = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_SHORT_ID = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
_SETTING_KEY = re.compile(r"^[a-z][a-z0-9_]{0,47}$")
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


def _settings(value: Any) -> dict[str, Any]:
    """The call's Feel settings. The keys are open, so a switch a later ticket adds needs no
    change here, but each value is a plain scalar."""
    if not isinstance(value, dict) or not value or len(value) > MAX_SETTINGS:
        raise _bad(f"settings must be an object of 1-{MAX_SETTINGS} Feel settings.")
    for key, setting in value.items():
        if not _SETTING_KEY.fullmatch(key):
            raise _bad("settings keys must be snake_case names.")
        if isinstance(setting, str):
            if len(setting) > MAX_SETTING_CHARS:
                raise _bad(f"settings.{key} is over {MAX_SETTING_CHARS} characters.")
        elif setting is not None and not isinstance(setting, (bool, int, float)):
            raise _bad(f"settings.{key} must be a string, number, true, false or null.")
    return dict(value)


def _transcript(value: Any) -> list[dict[str, Any]]:
    if not isinstance(value, list) or len(value) > MAX_LINES:
        raise _bad(f"transcript must be a list of at most {MAX_LINES} lines.")
    lines = []
    for line in value:
        if not isinstance(line, dict):
            raise _bad("each transcript line must be an object.")
        _only(line, {"at_ms", "speaker", "bot", "text"}, "a transcript line")
        if line.get("speaker") not in SPEAKERS:
            raise _bad(f"a transcript line's speaker must be one of {', '.join(SPEAKERS)}.")
        text = line.get("text")
        if not isinstance(text, str) or not text.strip() or len(text) > MAX_LINE_CHARS:
            raise _bad(f"a transcript line's text must be 1-{MAX_LINE_CHARS} characters.")
        bot = line.get("bot")
        if line["speaker"] == "bot":
            _id(bot, "a bot line's bot")
        elif bot is not None:
            raise _bad("only a bot line names a bot.")
        lines.append({"at_ms": _int(line.get("at_ms"), "a transcript line's at_ms"),
                      "speaker": line["speaker"], "bot": bot, "text": text})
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
        record["transcript"] = _transcript(body.get("transcript"))
        record.update({key: check(body[key]) for key, check in _MOMENT_FIELDS.items() if key in body})
    else:
        _only(body, common | {"turns"}, "a timings record")
        record["turns"] = _turns(body.get("turns"))
    return record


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
        try:
            self.prune()
        except OSError as exc:
            logger.warning("cockpit: could not prune the feedback store: %s", exc.strerror)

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
            if candidate.is_file():
                return candidate
        return None

    def save(self, record: dict[str, Any], device_id: str) -> tuple[Path, bool]:
        """Store ``record``; returns its file and whether it was there already. Raises Refused
        (429) past ``MAX_RECORDS_PER_DAY`` records today."""
        self._ensure_root()
        self.prune()
        earlier = self.find(record["record_id"])
        if earlier is not None:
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
        # Created 600 (a umask can only narrow it); the fd is closed on every path.
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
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
            tmp.unlink(missing_ok=True)
            raise
        try:
            # link, not rename: a second copy of the same record arriving at once loses cleanly.
            os.link(tmp, final)
        except FileExistsError:
            return final, True
        finally:
            tmp.unlink(missing_ok=True)
        return final, False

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
    """``POST /cockpit/v0/feedback``, behind the device key like every route (the app's auth
    middleware). ``device_key`` is where that middleware leaves the verified device."""

    def _json(body: dict[str, Any], status: int) -> web.Response:
        return web.json_response(body, status=status)

    async def post_feedback(request: web.Request) -> web.Response:
        if store is None:
            return _json(contract.error_body("not_found", "This backend keeps no feedback."), 404)
        content_type = (request.content_type or "").lower()
        if content_type.startswith(_AUDIO_TYPES):
            return _json(contract.error_body("audio_refused", "The feedback intake never takes audio."), 415)
        if content_type != "application/json":
            return _json(contract.error_body("bad_request", "Feedback is sent as application/json."), 400)
        if request.content_length is not None and request.content_length > MAX_BODY_BYTES:
            return _json(contract.error_body("too_long", f"Feedback is at most {MAX_BODY_BYTES} bytes."), 413)
        raw = await request.read()
        if len(raw) > MAX_BODY_BYTES:
            return _json(contract.error_body("too_long", f"Feedback is at most {MAX_BODY_BYTES} bytes."), 413)
        device = request[device_key]
        try:
            record = validate(parse(raw))
            _path, duplicate = store.save(record, device.device_id)
        except Refused as refused:
            return _json(contract.error_body(refused.code, str(refused)), refused.status)
        # The kind only: never a value from the record, which may hold Burooj's words.
        logger.info("cockpit: %s a %s feedback record", "already had" if duplicate else "stored", record["kind"])
        return _json({"contract": contract.CONTRACT_VERSION, "stored": True, "kind": record["kind"],
                      "record_id": record["record_id"], "duplicate": duplicate}, 200 if duplicate else 201)

    app.router.add_post(f"{contract.BASE_PATH}/feedback", post_feedback)
