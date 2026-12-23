"""Fake-HTTP and fake-WebSocket provider tests."""

from __future__ import annotations

import base64
import hashlib
import json
import socket
import struct
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable

from radio_model_service.providers import (
    GeminiDecisionsProvider,
    JevDecisionsProvider,
    OpenAIDecisionsProvider,
    OpenAIGptLiveProvider,
    OpenAIRealtimeProvider,
    ProviderError,
    _WS_GUID,
    classify_http_error,
)
from radio_model_service.types import Question


class _FakeUpstream(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, handler_fn: Callable[[str, dict[str, Any], dict[str, str]], tuple[int, dict[str, Any] | str]]):
        self.handler_fn = handler_fn
        self.seen: list[tuple[str, dict[str, Any], dict[str, str]]] = []
        super().__init__(("127.0.0.1", 0), _FakeHandler)


class _FakeHandler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:
        return

    def do_POST(self) -> None:
        server: _FakeUpstream = self.server  # type: ignore[assignment]
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
        headers = {k.lower(): v for k, v in self.headers.items()}
        server.seen.append((self.path, body, headers))
        status, payload = server.handler_fn(self.path, body, headers)
        raw = payload.encode("utf-8") if isinstance(payload, str) else json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        try:
            self.wfile.write(raw)
        except BrokenPipeError:
            pass


def _start(fn):
    srv = _FakeUpstream(fn)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv, f"http://127.0.0.1:{srv.server_address[1]}"


def _start_fake_ws_sideband(*, reply_closed: bool = True):
    """Minimal fake RFC 6455 sideband server recording received close events."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    sock.listen(4)
    port = sock.getsockname()[1]
    events: list[tuple[str, dict[str, Any]]] = []
    stop = threading.Event()

    def serve():
        sock.settimeout(0.2)
        while not stop.is_set():
            try:
                conn, _ = sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                conn.settimeout(2.0)
                buf = bytearray()
                while b"\r\n\r\n" not in buf:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    buf.extend(chunk)
                head_end = buf.index(b"\r\n\r\n")
                head = buf[:head_end].decode("iso-8859-1")
                del buf[: head_end + 4]
                lines = head.split("\r\n")
                path = lines[0].split(" ")[1]
                hdrs = {k.lower().strip(): v.strip() for l in lines[1:] if ":" in l for k, v in (l.split(":", 1),)}
                accept = base64.b64encode(hashlib.sha1((hdrs["sec-websocket-key"] + _WS_GUID).encode()).digest()).decode()
                conn.sendall(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\n"
                        "Upgrade: websocket\r\n"
                        "Connection: Upgrade\r\n"
                        f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
                    ).encode("ascii")
                )
                # Read one masked client frame
                while len(buf) < 6:
                    buf.extend(conn.recv(4096))
                length = buf[1] & 0x7F
                mask = bytes(buf[2:6])
                del buf[:6]
                while len(buf) < length:
                    buf.extend(conn.recv(4096))
                data = bytes(b ^ mask[i & 3] for i, b in enumerate(buf[:length]))
                events.append((path, json.loads(data.decode("utf-8"))))
                if reply_closed:
                    msg = json.dumps({"type": "session.closed", "session": {"id": "sess_ws"}}).encode("utf-8")
                    conn.sendall(bytes([0x81, len(msg)]) + msg)
                else:
                    conn.sendall(bytes([0x88, 0]))
            except (OSError, ValueError, KeyError):
                pass
            finally:
                conn.close()

    t = threading.Thread(target=serve, daemon=True)
    t.start()
    return sock, stop, port, events


class TestProviders(unittest.TestCase):
    def test_error_classification_definite_vs_ambiguous(self) -> None:
        body = json.dumps({
            "error": {
                "code": "credit_balance_exhausted",
                "type": "insufficient_quota",
                "message": "CANARY_PROMPT_WORDS your balance is empty",
            }
        })
        for status in (400, 402, 429):
            err = classify_http_error(status, body)
            self.assertEqual(err.code, "no_credit")
            self.assertTrue(err.definite_refusal)
            self.assertNotIn("CANARY_PROMPT_WORDS", err.reason)

        self.assertTrue(classify_http_error(400, "{}").definite_refusal)
        self.assertTrue(classify_http_error(401, "{}").definite_refusal)
        self.assertTrue(classify_http_error(429, "{}").definite_refusal)
        self.assertFalse(classify_http_error(408, "{}").definite_refusal)
        self.assertFalse(classify_http_error(500, "{}").definite_refusal)
        self.assertFalse(classify_http_error(503, "{}").definite_refusal)

        # Item 7: message substrings must NOT trigger no_credit; exact code/type or HTTP 402 must.
        msg_only = json.dumps({
            "error": {"code": "server_error", "type": "api_error", "message": "credit_balance_exhausted payment_required"}
        })
        self.assertNotEqual(classify_http_error(400, msg_only).code, "no_credit")
        self.assertEqual(classify_http_error(400, json.dumps({"error": {"code": "insufficient_quota"}})).code, "no_credit")
        self.assertEqual(classify_http_error(402, "{}").code, "no_credit")

    def test_gemini_success_usage_and_single_refusal(self) -> None:
        def handler(path, body, headers):
            self.assertEqual(path, "/v1beta/decisions")
            self.assertEqual(headers.get("x-goog-api-key"), "gem-key")
            return 200, {
                "answers": {
                    "is_cmd": {"type": "noul", "noul": 0.9, "confidence": 0.95},
                    "app": {"type": "refusal"},
                    "risk": {"type": "score", "score": 0.2},
                },
                "usage": {"total_input_tokens": 120},
            }

        srv, base = _start(handler)
        try:
            prov = GeminiDecisionsProvider("gemini-paid", base_url=f"{base}/v1beta")
            qs = [
                Question("is_cmd", "predicate", "Is it a command?"),
                Question("app", "choice", "Which app?", options=("clock", "notes")),
                Question("risk", "score", "Risk?", levels=5),
            ]
            res = prov.decide("gem-key", qs, text="Open the clock")
            self.assertEqual(res.input_tokens, 120)
            self.assertEqual(res.answers[0].probability, 0.9)
            self.assertTrue(res.answers[1].refused)
            self.assertEqual(res.answers[2].score, 0.2)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_gemini_malformed_and_timeout_are_not_definite_refusals(self) -> None:
        srv_bad, base_bad = _start(lambda _p, _b, _h: (200, "not-json"))
        try:
            prov = GeminiDecisionsProvider("gemini-paid", base_url=base_bad)
            with self.assertRaises(ProviderError) as ctx:
                prov.decide("k", [Question("q", "predicate", "?")], text="hi")
            self.assertEqual(ctx.exception.code, "malformed")
            self.assertFalse(ctx.exception.definite_refusal)
        finally:
            srv_bad.shutdown()
            srv_bad.server_close()

        def slow(_p, _b, _h):
            time.sleep(0.4)
            return 200, {"answers": {}}

        srv_slow, base_slow = _start(slow)
        try:
            prov = GeminiDecisionsProvider("gemini-paid", base_url=base_slow)
            with self.assertRaises(ProviderError) as ctx:
                prov.decide("k", [Question("q", "predicate", "?")], text="hi", timeout_s=0.1)
            self.assertEqual(ctx.exception.code, "timeout")
            self.assertFalse(ctx.exception.definite_refusal)
        finally:
            srv_slow.shutdown()
            srv_slow.server_close()

    def test_jev_openrouter_and_openai_decisions(self) -> None:
        def handler(path, body, headers):
            if path == "/api/v1/decisions":
                return 200, {"answers": {"q": {"type": "noul", "noul": 0.42}}, "usage": {"prompt_tokens": 55}}
            if path == "/v1/decisions":
                return 200, {"answers": [{"name": "q", "type": "predicate", "probability": 0.88}]}
            return 404, {}

        srv, base = _start(handler)
        try:
            jev = JevDecisionsProvider("jev", base_url=f"{base}/api/v1", openrouter=True)
            r1 = jev.decide("or-key", [Question("q", "predicate", "?")], text="test")
            self.assertEqual(r1.answers[0].probability, 0.42)
            self.assertEqual(r1.input_tokens, 55)

            oa = OpenAIDecisionsProvider("openai-decisions", base_url=f"{base}/v1")
            r2 = oa.decide("oa-key", [Question("q", "predicate", "?")], text="test")
            self.assertEqual(r2.answers[0].probability, 0.88)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_gpt_live_sideband_close_and_malformed_session_id(self) -> None:
        ws_sock, ws_stop, ws_port, ws_events = _start_fake_ws_sideband(reply_closed=True)
        ws_fail_sock, ws_fail_stop, ws_fail_port, _ = _start_fake_ws_sideband(reply_closed=False)

        def handler(path, body, headers):
            if path == "/v1/live/sessions":
                if headers.get("authorization") == "Bearer empty-key":
                    return 429, {"error": {"code": "credit_balance_exhausted", "type": "billing"}}
                if headers.get("authorization") == "Bearer bad-sdp-key":
                    return 201, {"session": {"id": "sess_leak"}, "transport": {"type": "webrtc", "sdp": "BAD"}}
                return 201, {
                    "session": {"id": "sess_ws"},
                    "transport": {"type": "webrtc", "sdp": "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n"},
                }
            if path == "/v1/realtime/client_secrets":
                return 200, {"value": "ek_fake_secret", "expires_at": 1800000000}
            return 404, {}

        srv, base = _start(handler)
        try:
            live_ok = OpenAIGptLiveProvider(base_url=f"http://127.0.0.1:{ws_port}/v1")
            self.assertEqual(live_ok.hangup_session("ok-key", "sess_ws"), "confirmed")
            self.assertEqual(ws_events[0][0], "/v1/live/sessions/sess_ws/attach")
            self.assertEqual(ws_events[0][1], {"type": "session.close"})

            live_fail = OpenAIGptLiveProvider(base_url=f"http://127.0.0.1:{ws_fail_port}/v1")
            self.assertEqual(live_fail.hangup_session("ok-key", "sess_ws"), "unconfirmed")

            live_http = OpenAIGptLiveProvider(base_url=f"{base}/v1")
            answer = live_http.create_webrtc_session("ok-key", "v=0\r\noffer\r\n").sdp_answer
            self.assertTrue(answer.endswith("\r\n"))
            with self.assertRaises(ProviderError) as ctx:
                live_http.create_webrtc_session("bad-sdp-key", "v=0\r\noffer\r\n")
            self.assertEqual(ctx.exception.code, "malformed")
            self.assertFalse(ctx.exception.definite_refusal)
            self.assertEqual(ctx.exception.session_id, "sess_leak")

            with self.assertRaises(ProviderError) as ctx2:
                live_http.create_webrtc_session("empty-key", "v=0\r\noffer\r\n")
            self.assertEqual(ctx2.exception.code, "no_credit")
            self.assertTrue(ctx2.exception.definite_refusal)

            rt = OpenAIRealtimeProvider(base_url=f"{base}/v1")
            secret = rt.create_client_secret("ok-key", ttl_seconds=60)
            self.assertEqual(secret.value, "ek_fake_secret")
        finally:
            ws_stop.set()
            ws_fail_stop.set()
            ws_sock.close()
            ws_fail_sock.close()
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
