"""Private HTTP server for Radio's model service.

- Refuses wildcard binds (0.0.0.0, ::, "") by default.
- Requires Radio's client key on every /v1/* route (constant-time check).
- Never logs keys, headers, query strings, prompt words, SDP offers/answers, or bodies.
"""

from __future__ import annotations

import hmac
import ipaddress
import json
import logging
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable, Mapping
from urllib.parse import urlsplit

from .service import ModelService, NoProviderAvailable, REALTIME_FIXED_TTL_S
from .spend import SpendLimitExceeded
from .types import ValidationError, parse_images, parse_questions

logger = logging.getLogger("radio_model_service.http")

MAX_BODY_BYTES = 2_000_000
MAX_SDP_BYTES = 256_000
DEFAULT_CONNECTION_TIMEOUT_S = 10.0
DEFAULT_MAX_WORKERS = 16
_HANGUP_RE = re.compile(r"^/v1/live/sessions/([A-Za-z0-9_.:-]{1,128})/hangup$")
_PRIVATE_NETWORKS = (
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
    ipaddress.ip_network("100.64.0.0/10"),
    ipaddress.ip_network("fc00::/7"),
)


def is_private_bind_host(host: str) -> bool:
    """Return True if host is loopback, RFC1918/ULA private, or Tailscale CGNAT (100.64/10)."""
    cleaned = host.strip()
    if not cleaned or cleaned in ("0.0.0.0", "::", "*"):
        return False
    if cleaned == "localhost":
        return True
    try:
        ip = ipaddress.ip_address(cleaned)
    except ValueError:
        return False
    if ip.is_unspecified:
        return False
    if ip.is_loopback:
        return True
    return any(ip in net for net in _PRIVATE_NETWORKS if ip.version == net.version)


def _extract_presented_key(headers: Mapping[str, str]) -> str:
    auth = headers.get("Authorization", "")
    if auth:
        scheme, _, token = auth.partition(" ")
        if scheme.lower() == "bearer" and token.strip():
            return token.strip()
    alt = headers.get("X-Radio-Key", "")
    return alt.strip() if alt else ""


def _route_label(path: str) -> str:
    if path == "/healthz":
        return "/healthz"
    if path in ("/v1/providers", "/v1/spend", "/v1/decisions", "/v1/live/sessions", "/v1/realtime/client_secrets"):
        return path
    if _HANGUP_RE.fullmatch(path):
        return "/v1/live/sessions/:id/hangup"
    return "/unknown"


class RadioHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        service: ModelService,
        client_keys_loader: Callable[[], dict[str, str]],
        *,
        allow_public_bind: bool = False,
        max_workers: int = DEFAULT_MAX_WORKERS,
        connection_timeout_s: float = DEFAULT_CONNECTION_TIMEOUT_S,
    ) -> None:
        host = server_address[0]
        if not allow_public_bind and not is_private_bind_host(host):
            raise ValueError(f"refusing to bind non-private host: {host!r}")
        self.service = service
        self._client_keys_loader = client_keys_loader
        self.connection_timeout_s = float(connection_timeout_s)
        self._worker_slots = threading.BoundedSemaphore(max(1, int(max_workers)))
        super().__init__(server_address, RadioRequestHandler)

    def process_request(self, request: Any, client_address: Any) -> None:
        if not self._worker_slots.acquire(blocking=False):
            try:
                body = b'{"error": {"code": "busy", "message": "too many concurrent requests"}}'
                resp = (
                    b"HTTP/1.1 503 Service Unavailable\r\n"
                    b"Content-Type: application/json\r\n"
                    b"Cache-Control: no-store\r\n"
                    b"Connection: close\r\n"
                    b"Content-Length: " + str(len(body)).encode("ascii") + b"\r\n\r\n" + body
                )
                request.settimeout(1.0)
                request.sendall(resp)
            except OSError:
                pass
            finally:
                self.shutdown_request(request)
            return
        t = threading.Thread(target=self.process_request_thread, args=(request, client_address), daemon=True)
        t.start()

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._worker_slots.release()

    def authenticate(self, presented: str) -> str | None:
        if not presented:
            return None
        keys = self._client_keys_loader()
        matched_name: str | None = None
        for name, secret in keys.items():
            if secret and hmac.compare_digest(presented.encode("utf-8"), secret.encode("utf-8")):
                matched_name = name
        return matched_name


class RadioRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self) -> None:
        server: RadioHTTPServer = self.server  # type: ignore[assignment]
        self.timeout = server.connection_timeout_s
        super().setup()

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        # Suppress stdlib request logging (it writes raw request lines and query strings to stderr).
        return

    def _send_json(self, status: int, body: dict[str, Any]) -> None:
        payload = json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(payload)

    def _send_error(self, status: int, code: str, message: str, **extra: Any) -> None:
        err: dict[str, Any] = {"code": code, "message": message}
        err.update(extra)
        self._send_json(status, {"error": err})

    def _read_json(self, *, max_bytes: int = MAX_BODY_BYTES) -> dict[str, Any]:
        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            raise ValidationError("missing Content-Length")
        try:
            length = int(raw_len)
        except ValueError:
            raise ValidationError("invalid Content-Length") from None
        if length < 0 or length > max_bytes:
            raise ValidationError("request body exceeds size limit")
        raw = self.rfile.read(length) if length > 0 else b""
        try:
            decoded = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            raise ValidationError("body must be valid JSON") from None
        if not isinstance(decoded, dict):
            raise ValidationError("body must be a JSON object")
        return decoded

    def _require_auth(self) -> str | None:
        server: RadioHTTPServer = self.server  # type: ignore[assignment]
        presented = _extract_presented_key(self.headers)
        client_name = server.authenticate(presented)
        if client_name is None:
            self._send_error(401, "unauthorized", "missing or invalid Radio client key")
            return None
        return client_name

    def _dispatch(self, method: str) -> int:
        server: RadioHTTPServer = self.server  # type: ignore[assignment]
        path = urlsplit(self.path).path

        if method == "GET" and path == "/healthz":
            self._send_json(200, {"ok": True, "service": "radio-model-service"})
            return 200

        if not path.startswith("/v1/"):
            self._send_error(404, "not_found", "unknown route")
            return 404

        client_name = self._require_auth()
        if client_name is None:
            return 401

        try:
            if method == "GET" and path == "/v1/providers":
                self._send_json(200, server.service.status_snapshot())
                return 200

            if method == "GET" and path == "/v1/spend":
                self._send_json(200, server.service.spend_snapshot())
                return 200

            if method == "POST" and path == "/v1/decisions":
                body = self._read_json(max_bytes=MAX_BODY_BYTES)
                questions = parse_questions(body.get("questions"))
                images = parse_images(body.get("images"))
                text = body.get("text", "")
                if not isinstance(text, str):
                    raise ValidationError("text must be a string")
                state = body.get("state")
                if state is not None and not isinstance(state, dict):
                    raise ValidationError("state must be an object")
                provider = body.get("provider")
                if provider is not None and not isinstance(provider, str):
                    raise ValidationError("provider must be a string")
                words_only = body.get("words_only", False)
                if type(words_only) is not bool:
                    raise ValidationError("words_only must be a boolean")
                timeout_s = body.get("timeout_s")
                if timeout_s is not None and (
                    isinstance(timeout_s, bool)
                    or type(timeout_s) not in (int, float)
                    or not (0.2 <= float(timeout_s) <= 60.0)
                ):
                    raise ValidationError("timeout_s must be between 0.2 and 60")
                deadline_s = body.get("deadline_s")
                if deadline_s is not None and (
                    isinstance(deadline_s, bool)
                    or type(deadline_s) not in (int, float)
                    or not (0.2 <= float(deadline_s) <= 60.0)
                ):
                    raise ValidationError("deadline_s must be between 0.2 and 60")
                result = server.service.decide(
                    questions,
                    text=text,
                    images=images,
                    state=state,
                    provider=provider,
                    words_only=words_only,
                    timeout_s=float(timeout_s) if timeout_s is not None else None,
                    deadline_s=float(deadline_s) if deadline_s is not None else None,
                )
                self._send_json(200, result)
                return 200

            if method == "POST" and path == "/v1/live/sessions":
                body = self._read_json(max_bytes=MAX_SDP_BYTES)
                sdp = body.get("sdp")
                model = body.get("model")
                voice = body.get("voice")
                instructions = body.get("instructions", "")
                history = body.get("input")
                max_seconds = body.get("max_seconds")
                if not isinstance(instructions, str):
                    raise ValidationError("instructions must be a string")
                if model is not None and not isinstance(model, str):
                    raise ValidationError("model must be a string")
                if voice is not None and not isinstance(voice, str):
                    raise ValidationError("voice must be a string")
                if history is not None and not isinstance(history, list):
                    raise ValidationError("input must be a list")
                if max_seconds is not None and type(max_seconds) is not int:
                    raise ValidationError("max_seconds must be an integer")
                result = server.service.create_live_session(
                    sdp,  # type: ignore[arg-type]
                    model=model,
                    voice=voice,
                    instructions=instructions,
                    history=history,
                    max_seconds=max_seconds,
                )
                self._send_json(201, result)
                return 201

            hangup_match = _HANGUP_RE.fullmatch(path) if method == "POST" else None
            if hangup_match:
                session_id = hangup_match.group(1)
                result = server.service.hangup_live_session(session_id)
                self._send_json(200, result)
                return 200

            if method == "POST" and path == "/v1/realtime/client_secrets":
                body = self._read_json(max_bytes=128_000)
                model = body.get("model")
                voice = body.get("voice")
                instructions = body.get("instructions", "")
                ttl_seconds = body.get("ttl_seconds", REALTIME_FIXED_TTL_S)
                tools = body.get("tools")
                tool_choice = body.get("tool_choice", "auto")
                if not isinstance(instructions, str):
                    raise ValidationError("instructions must be a string")
                if model is not None and not isinstance(model, str):
                    raise ValidationError("model must be a string")
                if voice is not None and not isinstance(voice, str):
                    raise ValidationError("voice must be a string")
                if tools is not None and not isinstance(tools, list):
                    raise ValidationError("tools must be a list")
                if not isinstance(tool_choice, str):
                    raise ValidationError("tool_choice must be a string")
                result = server.service.create_realtime_secret(
                    model=model,
                    voice=voice,
                    instructions=instructions,
                    ttl_seconds=ttl_seconds,
                    tools=tools,
                    tool_choice=tool_choice,
                )
                self._send_json(200, result)
                return 200

            self._send_error(404, "not_found", "unknown route")
            return 404
        except ValidationError as exc:
            self._send_error(400, "bad_request", str(exc))
            return 400
        except SpendLimitExceeded as exc:
            self._send_error(
                402,
                "spend_limit_reached",
                f"{exc.category} spending limit reached",
                category=exc.category,
                remaining_usd=exc.remaining_usd,
                required_usd=exc.required_usd,
            )
            return 402
        except NoProviderAvailable as exc:
            code = "no_credit" if exc.status == 402 else "provider_unavailable"
            self._send_error(exc.status, code, str(exc), attempts=exc.attempts)
            return exc.status
        except Exception as exc:  # pragma: no cover - defensive
            logger.error("unhandled request error route=%s err=%s", _route_label(path), type(exc).__name__)
            self._send_error(500, "internal_error", "internal server error")
            return 500

    def do_GET(self) -> None:  # noqa: N802
        started = time.monotonic()
        status = self._dispatch("GET")
        ms = round((time.monotonic() - started) * 1000)
        logger.info("http method=GET route=%s status=%d ms=%d", _route_label(urlsplit(self.path).path), status, ms)

    def do_POST(self) -> None:  # noqa: N802
        started = time.monotonic()
        status = self._dispatch("POST")
        ms = round((time.monotonic() - started) * 1000)
        logger.info("http method=POST route=%s status=%d ms=%d", _route_label(urlsplit(self.path).path), status, ms)
