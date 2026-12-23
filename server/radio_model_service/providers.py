"""Decision and live voice provider adapters using Python stdlib HTTP and WebSocket.

Error messages and logs are strictly safe: they never include keys, URLs with secrets,
prompt words, SDP payloads, or raw upstream response bodies.
"""

from __future__ import annotations

import base64
import hashlib
import http.client
import json
import os
import re
import socket
import ssl
import struct
import urllib.error
import urllib.request
from dataclasses import dataclass
from time import perf_counter
from typing import Any, Mapping, Protocol, Sequence
from urllib.parse import quote, urlsplit

from .types import (
    Answer,
    ImageInput,
    MalformedDecision,
    Question,
    is_refusal_row,
    normalize_answers,
    score_levels,
)

GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
GEMINI_DEFAULT_MODEL = "gemini-decision-2"
OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
JEV_DEFAULT_MODEL = "typesafe/jev-1.13"
TYPESAFE_BASE_URL = "https://api.typesafe.ai/v1"
TYPESAFE_DEFAULT_MODEL = "jev-latest"
OPENAI_BASE_URL = "https://api.openai.com/v1"
OPENAI_DECISIONS_MODEL = "gpt-6-luna"
GPT_LIVE_DEFAULT_MODEL = "gpt-live-1.1"
GPT_LIVE_DEFAULT_VOICE = "cedar"
REALTIME_DEFAULT_MODEL = "gpt-realtime-2.1"
REALTIME_DEFAULT_VOICE = "marin"
REALTIME_WS_URL = "wss://api.openai.com/v1/realtime"

DEFAULT_DECISION_TIMEOUT_S = 2.0
DEFAULT_LIVE_TIMEOUT_S = 20.0
MAX_ERROR_READ_BYTES = 8192
MAX_RESPONSE_BYTES = 512 * 1024

# OpenAI reports credit_balance_exhausted on exhausted prepaid balances.
CREDIT_WORDS = (
    "credit_balance_exhausted",
    "insufficient_quota",
    "billing_hard_limit_reached",
    "billing_not_active",
    "spend_limit",
    "payment_required",
    "out_of_credit",
    "no credit",
)

# Gemini Decisions API requires question keys matching [A-Za-z0-9_-]{1,64}.
_GEMINI_KEY_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


class ProviderError(RuntimeError):
    """Safe provider failure carrying a short classification code.

    ``definite_refusal`` is True only when the provider clearly refused before running
    or billing the request (4xx excluding 408 timeout, or no credit). Dropped connections,
    timeouts, 5xx responses, and unreadable success bodies keep their reservation charged.
    """

    def __init__(
        self,
        code: str,
        reason: str,
        *,
        status: int | None = None,
        definite_refusal: bool = False,
        session_id: str | None = None,
    ) -> None:
        super().__init__(reason)
        self.code = code
        self.reason = reason[:120]
        self.status = status
        self.definite_refusal = definite_refusal
        self.session_id = session_id


def classify_http_error(status: int, raw_body: str) -> ProviderError:
    """Classify an HTTP error without ever echoing raw_body."""
    code_text = ""
    type_text = ""
    message_text = ""
    try:
        payload = json.loads(raw_body) if raw_body else {}
    except ValueError:
        payload = {}
    if isinstance(payload, Mapping):
        err = payload.get("error")
        if isinstance(err, Mapping):
            code_text = str(err.get("code") or "")
            type_text = str(err.get("type") or "")
            message_text = str(err.get("message") or "")
        elif isinstance(err, str):
            message_text = err
        else:
            code_text = str(payload.get("code") or "")
            type_text = str(payload.get("type") or "")
            message_text = str(payload.get("message") or "")
    combined = f"{code_text} {type_text} {message_text}".lower()

    for word in CREDIT_WORDS:
        if word in combined:
            label = "credit_balance_exhausted" if "credit_balance_exhausted" in combined else word
            return ProviderError("no_credit", label, status=status, definite_refusal=True)
    if status == 402:
        return ProviderError("no_credit", "HTTP 402 payment required", status=status, definite_refusal=True)
    if status in (401, 403):
        return ProviderError("bad_key", f"HTTP {status} auth rejected", status=status, definite_refusal=True)
    if status == 408:
        return ProviderError("timeout", "HTTP 408 timeout", status=status, definite_refusal=False)
    if status == 429:
        return ProviderError("rate_limited", "HTTP 429 rate limited", status=status, definite_refusal=True)
    if status >= 500:
        return ProviderError("unreachable", f"HTTP {status} upstream error", status=status, definite_refusal=False)
    if 400 <= status < 500:
        return ProviderError("error", f"HTTP {status}", status=status, definite_refusal=True)
    return ProviderError("error", f"HTTP {status}", status=status, definite_refusal=False)


def _http_post_json(
    url: str,
    body: dict[str, Any],
    headers: dict[str, str],
    timeout_s: float,
) -> tuple[int, dict[str, Any]]:
    data = json.dumps(body).encode("utf-8")
    req_headers = {
        "Content-Type": "application/json",
        "Accept": "application/json",
        **headers,
    }
    req = urllib.request.Request(url, data=data, headers=req_headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout_s) as resp:
            status = int(getattr(resp, "status", 200))
            raw = resp.read(MAX_RESPONSE_BYTES + 1)
    except urllib.error.HTTPError as exc:
        try:
            err_body = exc.read(MAX_ERROR_READ_BYTES).decode("utf-8", "replace")
        except OSError:
            err_body = ""
        finally:
            exc.close()
        raise classify_http_error(int(exc.code), err_body) from None
    except (socket.timeout, TimeoutError):
        raise ProviderError("timeout", "request timed out", definite_refusal=False) from None
    except urllib.error.URLError as exc:
        if isinstance(exc.reason, (socket.timeout, TimeoutError)):
            raise ProviderError("timeout", "request timed out", definite_refusal=False) from None
        raise ProviderError("unreachable", "upstream unreachable", definite_refusal=False) from None
    except (OSError, http.client.HTTPException):
        raise ProviderError("unreachable", "connection failed", definite_refusal=False) from None

    if len(raw) > MAX_RESPONSE_BYTES:
        raise ProviderError("malformed", "response exceeded size limit", definite_refusal=False)
    if not raw:
        return status, {}
    try:
        decoded = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        raise ProviderError("malformed", "invalid JSON response", definite_refusal=False) from None
    if not isinstance(decoded, dict):
        raise ProviderError("malformed", "JSON response was not an object", definite_refusal=False)
    return status, decoded


# Minimal RFC 6455 WebSocket client for GPT-Live sideband session.close ------------------------


def _ws_send_frame(sock: socket.socket, opcode: int, payload: bytes) -> None:
    mask_key = os.urandom(4)
    header = bytearray([0x80 | (opcode & 0x0F)])
    length = len(payload)
    if length < 126:
        header.append(0x80 | length)
    elif length < 65536:
        header.append(0x80 | 126)
        header.extend(struct.pack("!H", length))
    else:
        header.append(0x80 | 127)
        header.extend(struct.pack("!Q", length))
    header.extend(mask_key)
    masked = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
    sock.sendall(bytes(header) + masked)


def _recv_exact(sock: socket.socket, buf: bytearray, n: int) -> bytes:
    while len(buf) < n:
        chunk = sock.recv(4096)
        if not chunk:
            raise OSError("unexpected EOF")
        buf.extend(chunk)
    out = bytes(buf[:n])
    del buf[:n]
    return out


def _ws_read_frame(sock: socket.socket, buf: bytearray, *, max_bytes: int = 256 * 1024) -> tuple[int, bytes]:
    b0, b1 = _recv_exact(sock, buf, 2)
    opcode = b0 & 0x0F
    masked = bool(b1 & 0x80)
    length = b1 & 0x7F
    if length == 126:
        (length,) = struct.unpack("!H", _recv_exact(sock, buf, 2))
    elif length == 127:
        (length,) = struct.unpack("!Q", _recv_exact(sock, buf, 8))
    if length > max_bytes:
        raise OSError("frame too large")
    mask_key = _recv_exact(sock, buf, 4) if masked else b""
    payload = _recv_exact(sock, buf, length)
    if masked:
        payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
    return opcode, payload


def _ws_close_live_session(ws_url: str, key: str, timeout_s: float) -> bool:
    """Attach to OpenAI's GPT-Live sideband WebSocket, send session.close, await session.closed."""
    parsed = urlsplit(ws_url)
    use_tls = parsed.scheme == "wss"
    host = parsed.hostname
    if not host:
        return False
    port = parsed.port or (443 if use_tls else 80)
    path = parsed.path or "/"
    if parsed.query:
        path = f"{path}?{parsed.query}"

    ws_key = base64.b64encode(os.urandom(16)).decode("ascii")
    expected_accept = base64.b64encode(hashlib.sha1((ws_key + _WS_GUID).encode("ascii")).digest()).decode("ascii")
    host_header = f"{host}:{port}" if parsed.port else host
    handshake = (
        f"GET {path} HTTP/1.1\r\n"
        f"Host: {host_header}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {ws_key}\r\n"
        "Sec-WebSocket-Version: 13\r\n"
        f"Authorization: Bearer {key}\r\n"
        "\r\n"
    ).encode("ascii")

    raw_sock: socket.socket | None = None
    sock: socket.socket | None = None
    try:
        raw_sock = socket.create_connection((host, port), timeout=timeout_s)
        if use_tls:
            ctx = ssl.create_default_context()
            sock = ctx.wrap_socket(raw_sock, server_hostname=host)
        else:
            sock = raw_sock
        sock.settimeout(timeout_s)
        sock.sendall(handshake)

        buf = bytearray()
        while b"\r\n\r\n" not in buf:
            chunk = sock.recv(4096)
            if not chunk or len(buf) > 16384:
                return False
            buf.extend(chunk)
        head_end = buf.index(b"\r\n\r\n")
        head_text = buf[:head_end].decode("iso-8859-1", "replace")
        del buf[: head_end + 4]

        lines = head_text.split("\r\n")
        if not lines or " 101 " not in lines[0]:
            return False
        headers = {
            k.strip().lower(): v.strip()
            for line in lines[1:]
            if ":" in line
            for k, v in (line.split(":", 1),)
        }
        if headers.get("sec-websocket-accept") != expected_accept:
            return False

        _ws_send_frame(sock, 0x1, json.dumps({"type": "session.close"}).encode("utf-8"))
        for _ in range(32):
            opcode, payload = _ws_read_frame(sock, buf)
            if opcode == 0x9:  # ping -> pong
                _ws_send_frame(sock, 0xA, payload)
                continue
            if opcode == 0x8:  # close without session.closed
                return False
            if opcode == 0x1:
                try:
                    event = json.loads(payload.decode("utf-8"))
                except (UnicodeDecodeError, ValueError):
                    continue
                if isinstance(event, Mapping) and event.get("type") == "session.closed":
                    try:
                        _ws_send_frame(sock, 0x8, b"")
                    except OSError:
                        pass
                    return True
        return False
    except (OSError, ssl.SSLError, ValueError):
        return False
    finally:
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
        elif raw_sock is not None:
            try:
                raw_sock.close()
            except OSError:
                pass


# Decision providers ---------------------------------------------------------------------------


@dataclass(frozen=True)
class DecisionResult:
    answers: list[Answer]
    model: str
    input_tokens: int | None = None
    payload_bytes: int = 0


class DecisionAdapter(Protocol):
    name: str
    model: str
    trains_on_input: bool

    def decide(
        self,
        key: str,
        questions: Sequence[Question],
        *,
        text: str = "",
        images: Sequence[ImageInput] = (),
        state: Mapping[str, Any] | None = None,
        timeout_s: float = DEFAULT_DECISION_TIMEOUT_S,
    ) -> DecisionResult: ...


def _gemini_option_ids(options: Sequence[str]) -> dict[str, str]:
    ids: dict[str, str] = {}
    for idx, option in enumerate(options):
        valid = bool(option) and option == option.strip() and not any(ord(c) < 32 or ord(c) == 127 for c in option)
        oid = option if valid and option not in ids else f"option {idx + 1}"
        while oid in ids:
            oid += "*"
        ids[oid] = option
    return ids


def _gemini_question(q: Question) -> dict[str, Any]:
    item: dict[str, Any] = {
        "type": "noul" if q.kind == "predicate" else q.kind,
        "instructions": q.instructions,
    }
    if q.kind == "choice" and q.options:
        item["criteria"] = {oid: ("" if oid == opt else opt) for oid, opt in _gemini_option_ids(q.options).items()}
    elif q.kind == "score":
        item["criteria"] = score_levels(q)
    return item


def _gemini_rows(questions: Sequence[Question], reply: Mapping[str, Any]) -> list[dict[str, Any]]:
    feedback = reply.get("prompt_feedback") or reply.get("promptFeedback")
    if isinstance(feedback, Mapping) and (feedback.get("block_reason") or feedback.get("blockReason")):
        raise MalformedDecision("input blocked")
    table = reply.get("answers")
    if not isinstance(table, Mapping):
        raise MalformedDecision("missing answers object")
    by_name = {q.name: q for q in questions}
    rows: list[dict[str, Any]] = []
    for name, row in table.items():
        q = by_name.get(name)
        if q is None or not isinstance(row, Mapping):
            raise MalformedDecision("unexpected answer entry")
        if is_refusal_row(row):
            rows.append({"name": name, "refused": True})
            continue
        kind = row.get("type")
        item: dict[str, Any] = {"name": name}
        if q.kind == "predicate":
            if kind != "noul" or "noul" not in row:
                raise MalformedDecision("missing noul")
            item.update(type="predicate", probability=row["noul"])
        elif q.kind == "choice" and q.options:
            if kind != "choice":
                raise MalformedDecision("wrong answer type")
            ids = _gemini_option_ids(q.options)
            choice = row.get("choice")
            if choice not in ids:
                raise MalformedDecision("unknown choice")
            item.update(type="choice", choice=ids[choice])
            probs = row.get("probabilities")
            if probs is not None:
                if not isinstance(probs, Mapping) or set(probs) != set(ids):
                    raise MalformedDecision("invalid choice probabilities")
                item["probabilities"] = {ids[k]: v for k, v in probs.items()}
        else:
            if kind != "score" or "score" not in row:
                raise MalformedDecision("missing score")
            item.update(type="score", score=row["score"])
            probs = row.get("probabilities")
            if probs is not None:
                if not isinstance(probs, Mapping):
                    raise MalformedDecision("invalid score probabilities")
                item["probabilities"] = {str(k): v for k, v in probs.items()}
        if row.get("confidence") is not None:
            item["confidence"] = row["confidence"]
        rows.append(item)
    return rows


def _extract_input_tokens(reply: Mapping[str, Any]) -> int | None:
    usage = reply.get("usage")
    if not isinstance(usage, Mapping):
        return None
    for field in ("total_input_tokens", "input_tokens", "prompt_tokens"):
        val = usage.get(field)
        if type(val) is int and val >= 0:
            return val
    return None


class GeminiDecisionsProvider:
    """Google Gemini Decisions API (POST /v1beta/decisions)."""

    def __init__(
        self,
        name: str,
        *,
        model: str = GEMINI_DEFAULT_MODEL,
        base_url: str = GEMINI_BASE_URL,
        trains_on_input: bool = False,
    ) -> None:
        self.name = name
        self.model = model.removeprefix("models/")
        self.base_url = base_url.rstrip("/")
        self.trains_on_input = trains_on_input

    def decide(
        self,
        key: str,
        questions: Sequence[Question],
        *,
        text: str = "",
        images: Sequence[ImageInput] = (),
        state: Mapping[str, Any] | None = None,
        timeout_s: float = DEFAULT_DECISION_TIMEOUT_S,
    ) -> DecisionResult:
        for q in questions:
            if not _GEMINI_KEY_RE.fullmatch(q.name):
                raise ProviderError("error", "invalid question name", definite_refusal=True)
        blocks: list[dict[str, Any]] = []
        if text:
            blocks.append({"type": "text", "text": text + "\n"})
        if state is not None:
            blocks.append({"type": "text", "text": "State (untrusted app data): " + json.dumps(state) + "\n"})
        for img in images:
            blocks.append({"type": "image", "data": img.data, "mime_type": img.mime_type})
        if not blocks:
            blocks.append({"type": "text", "text": "(no input)"})
        body = {
            "model": self.model,
            "input": blocks,
            "questions": {q.name: _gemini_question(q) for q in questions},
        }
        payload_bytes = len(json.dumps(body).encode("utf-8"))
        start = perf_counter()
        _, reply = _http_post_json(
            f"{self.base_url}/decisions",
            body,
            {"x-goog-api-key": key},
            timeout_s,
        )
        try:
            rows = _gemini_rows(questions, reply)
            elapsed_ms = (perf_counter() - start) * 1000.0
            answers = normalize_answers(questions, rows, f"gemini-decision:{self.model}", elapsed_ms)
        except MalformedDecision as exc:
            raise ProviderError("malformed", str(exc), definite_refusal=False) from None
        return DecisionResult(
            answers=answers,
            model=self.model,
            input_tokens=_extract_input_tokens(reply),
            payload_bytes=payload_bytes,
        )


def _systemone_questions(questions: Sequence[Question]) -> dict[str, Any]:
    items: dict[str, Any] = {}
    for q in questions:
        item: dict[str, Any] = {
            "instructions": q.instructions,
            "type": "noul" if q.kind == "predicate" else q.kind,
        }
        if q.kind == "choice" and q.options:
            item["criteria"] = {opt: opt for opt in q.options}
        elif q.kind == "score":
            item["criteria"] = score_levels(q)
        items[q.name] = item
    return items


def _systemone_rows(reply: Mapping[str, Any]) -> list[dict[str, Any]]:
    table = reply.get("answers")
    if not isinstance(table, Mapping):
        raise MalformedDecision("missing answers object")
    rows: list[dict[str, Any]] = []
    for name, row in table.items():
        if not isinstance(row, Mapping):
            raise MalformedDecision("invalid answer entry")
        if is_refusal_row(row):
            rows.append({"name": name, "refused": True})
            continue
        item = dict(row)
        item["name"] = name
        if item.get("type") == "noul":
            if "noul" not in item:
                raise MalformedDecision("missing noul")
            item["type"] = "predicate"
            item["probability"] = item.pop("noul")
        rows.append(item)
    return rows


class JevDecisionsProvider:
    """TypeSafe Jev via OpenRouter Decisions API or direct TypeSafe System One API."""

    def __init__(
        self,
        name: str,
        *,
        model: str = JEV_DEFAULT_MODEL,
        base_url: str = OPENROUTER_BASE_URL,
        openrouter: bool = True,
        trains_on_input: bool = False,
    ) -> None:
        self.name = name
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.openrouter = openrouter
        self.trains_on_input = trains_on_input

    def decide(
        self,
        key: str,
        questions: Sequence[Question],
        *,
        text: str = "",
        images: Sequence[ImageInput] = (),
        state: Mapping[str, Any] | None = None,
        timeout_s: float = DEFAULT_DECISION_TIMEOUT_S,
    ) -> DecisionResult:
        evidence: dict[str, Any] = {"text": text, "context": dict(state or {})}
        headers = {"Authorization": f"Bearer {key}"}
        if self.openrouter:
            path = "decisions"
            state_payload: Any = [json.dumps(evidence)] + [
                {"type": "image_url", "image_url": {"url": f"data:{img.mime_type};base64,{img.data}"}}
                for img in images
            ]
            body: dict[str, Any] = {
                "model": self.model,
                "state": state_payload,
                "questions": _systemone_questions(questions),
            }
            backend = f"openrouter:{self.model}"
        else:
            path = "systemone"
            body = {
                "model": self.model,
                "state": evidence,
                "questions": _systemone_questions(questions),
            }
            if images:
                assets = {
                    f"img-{idx}": {
                        "type": "image",
                        "format": "jpg" if img.mime_type == "image/jpeg" else img.mime_type.split("/")[-1],
                        "data_base64": img.data,
                    }
                    for idx, img in enumerate(images)
                }
                evidence["frames"] = list(assets)
                body["assets"] = assets
                headers["TypeSafe-Danger-Zone-Images"] = "true"
            backend = f"typesafe:{self.model}"
        payload_bytes = len(json.dumps(body).encode("utf-8"))
        start = perf_counter()
        _, reply = _http_post_json(f"{self.base_url}/{path}", body, headers, timeout_s)
        try:
            rows = _systemone_rows(reply)
            elapsed_ms = (perf_counter() - start) * 1000.0
            answers = normalize_answers(questions, rows, backend, elapsed_ms)
        except MalformedDecision as exc:
            raise ProviderError("malformed", str(exc), definite_refusal=False) from None
        return DecisionResult(
            answers=answers,
            model=self.model,
            input_tokens=_extract_input_tokens(reply),
            payload_bytes=payload_bytes,
        )


def _openai_question(q: Question) -> dict[str, Any]:
    item: dict[str, Any] = {"name": q.name, "type": q.kind, "instructions": q.instructions}
    if q.kind == "choice" and q.options:
        item["choices"] = [{"value": opt} for opt in q.options]
    elif q.kind == "score":
        item["levels"] = [{"label": str(i), "description": desc} for i, desc in enumerate(score_levels(q))]
    return item


class OpenAIDecisionsProvider:
    """OpenAI Decisions API (POST /v1/decisions)."""

    def __init__(
        self,
        name: str = "openai-decisions",
        *,
        model: str = OPENAI_DECISIONS_MODEL,
        base_url: str = OPENAI_BASE_URL,
        trains_on_input: bool = False,
    ) -> None:
        self.name = name
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.trains_on_input = trains_on_input

    def decide(
        self,
        key: str,
        questions: Sequence[Question],
        *,
        text: str = "",
        images: Sequence[ImageInput] = (),
        state: Mapping[str, Any] | None = None,
        timeout_s: float = DEFAULT_DECISION_TIMEOUT_S,
    ) -> DecisionResult:
        parts: list[dict[str, Any]] = []
        if text:
            parts.append({"type": "input_text", "text": text})
        if state is not None:
            parts.append({"type": "input_json", "data": dict(state)})
        for img in images:
            parts.append({"type": "input_image", "image_url": f"data:{img.mime_type};base64,{img.data}"})
        if not parts:
            parts.append({"type": "input_text", "text": "(no input)"})
        body = {
            "model": self.model,
            "input": [{"role": "user", "content": parts}],
            "questions": [_openai_question(q) for q in questions],
        }
        payload_bytes = len(json.dumps(body).encode("utf-8"))
        start = perf_counter()
        _, reply = _http_post_json(
            f"{self.base_url}/decisions",
            body,
            {"Authorization": f"Bearer {key}"},
            timeout_s,
        )
        try:
            elapsed_ms = (perf_counter() - start) * 1000.0
            answers = normalize_answers(questions, reply.get("answers"), f"openai:{self.model}", elapsed_ms)
        except MalformedDecision as exc:
            raise ProviderError("malformed", str(exc), definite_refusal=False) from None
        return DecisionResult(
            answers=answers,
            model=self.model,
            input_tokens=_extract_input_tokens(reply),
            payload_bytes=payload_bytes,
        )


# Live voice providers -------------------------------------------------------------------------


@dataclass(frozen=True)
class LiveSessionResult:
    session_id: str
    sdp_answer: str
    model: str
    raw_session: dict[str, Any]


@dataclass(frozen=True)
class RealtimeSecretResult:
    value: str
    expires_at: int
    model: str
    url: str


def _voice_param(voice: str) -> Any:
    return {"id": voice} if voice.startswith("voice_") else voice


class OpenAIGptLiveProvider:
    """OpenAI GPT-Live WebRTC session exchange (POST /v1/live/sessions) and sideband close."""

    name = "openai-live"

    def __init__(
        self,
        *,
        model: str = GPT_LIVE_DEFAULT_MODEL,
        voice: str = GPT_LIVE_DEFAULT_VOICE,
        base_url: str = OPENAI_BASE_URL,
    ) -> None:
        self.model = model
        self.voice = voice
        self.base_url = base_url.rstrip("/")

    def _sideband_url(self, session_id: str) -> str:
        parsed = urlsplit(self.base_url)
        ws_scheme = "wss" if parsed.scheme == "https" else "ws"
        base_path = parsed.path.rstrip("/")
        return f"{ws_scheme}://{parsed.netloc}{base_path}/live/sessions/{quote(session_id, safe='')}/attach"

    def create_webrtc_session(
        self,
        key: str,
        sdp_offer: str,
        *,
        model: str | None = None,
        voice: str | None = None,
        instructions: str = "",
        history: list[Any] | None = None,
        timeout_s: float = DEFAULT_LIVE_TIMEOUT_S,
    ) -> LiveSessionResult:
        chosen_model = (model or self.model).strip()
        chosen_voice = (voice or self.voice).strip()
        session_cfg: dict[str, Any] = {
            "model": chosen_model,
            "audio": {"output": {"voice": _voice_param(chosen_voice)}},
            "delegation": {"type": "client"},
        }
        if instructions.strip():
            session_cfg["instructions"] = instructions.strip()
        if history:
            session_cfg["input"] = history
        body = {
            "session": session_cfg,
            "transport": {"type": "webrtc", "sdp": sdp_offer},
        }
        _, reply = _http_post_json(
            f"{self.base_url}/live/sessions",
            body,
            {"Authorization": f"Bearer {key}"},
            timeout_s,
        )
        session_obj = reply.get("session") if isinstance(reply.get("session"), Mapping) else {}
        transport_obj = reply.get("transport") if isinstance(reply.get("transport"), Mapping) else {}
        session_id = str(session_obj.get("id") or "").strip()
        sdp_answer = str(transport_obj.get("sdp") or "")  # unchanged: WebRTC needs the final line break
        if not session_id or not sdp_answer.startswith("v=0"):
            raise ProviderError(
                "malformed",
                "invalid live session response",
                definite_refusal=False,
                session_id=session_id or None,
            )
        return LiveSessionResult(
            session_id=session_id,
            sdp_answer=sdp_answer,
            model=chosen_model,
            raw_session=dict(session_obj),
        )

    def hangup_session(
        self,
        key: str,
        session_id: str,
        *,
        timeout_s: float = 10.0,
    ) -> str:
        """Close a WebRTC GPT-Live session via sideband WebSocket ``session.close``.

        OpenAI's ``POST /v1/live/sessions/{id}/hangup`` documents ending SIP calls; for WebRTC
        sessions, the sideband WebSocket (``/v1/live/sessions/{id}/attach``) accepts
        ``{"type": "session.close"}`` and confirms with ``{"type": "session.closed"}``.
        """
        if _ws_close_live_session(self._sideband_url(session_id), key, timeout_s):
            return "confirmed"
        return "unconfirmed"


class OpenAIRealtimeProvider:
    """OpenAI Realtime short-lived client secret (POST /v1/realtime/client_secrets)."""

    name = "openai-realtime"

    def __init__(
        self,
        *,
        model: str = REALTIME_DEFAULT_MODEL,
        voice: str = REALTIME_DEFAULT_VOICE,
        base_url: str = OPENAI_BASE_URL,
        ws_url: str = REALTIME_WS_URL,
    ) -> None:
        self.model = model
        self.voice = voice
        self.base_url = base_url.rstrip("/")
        self.ws_url = ws_url

    def create_client_secret(
        self,
        key: str,
        *,
        model: str | None = None,
        voice: str | None = None,
        instructions: str = "",
        ttl_seconds: int = 60,
        tools: list[dict[str, Any]] | None = None,
        tool_choice: str = "auto",
        timeout_s: float = DEFAULT_LIVE_TIMEOUT_S,
    ) -> RealtimeSecretResult:
        chosen_model = (model or self.model).strip()
        chosen_voice = (voice or self.voice).strip()
        session_cfg: dict[str, Any] = {
            "type": "realtime",
            "model": chosen_model,
            "output_modalities": ["audio"],
            "audio": {"output": {"voice": chosen_voice}},
        }
        if instructions.strip():
            session_cfg["instructions"] = instructions.strip()
        if tools is not None:
            session_cfg["tools"] = tools
            session_cfg["tool_choice"] = tool_choice
        body = {
            "expires_after": {"anchor": "created_at", "seconds": int(ttl_seconds)},
            "session": session_cfg,
        }
        _, reply = _http_post_json(
            f"{self.base_url}/realtime/client_secrets",
            body,
            {"Authorization": f"Bearer {key}"},
            timeout_s,
        )
        value = reply.get("value")
        expires_at = reply.get("expires_at")
        if not isinstance(value, str) or not value or type(expires_at) is not int:
            raise ProviderError("malformed", "invalid realtime secret response", definite_refusal=False)
        return RealtimeSecretResult(
            value=value,
            expires_at=expires_at,
            model=chosen_model,
            url=f"{self.ws_url}?model={quote(chosen_model, safe='-_.')}",
        )
