"""Fake-HTTP provider tests: success, credit_balance_exhausted, 402, timeout, malformed."""

from __future__ import annotations

import json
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
        self.wfile.write(raw)


def _start(fn):
    srv = _FakeUpstream(fn)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv, f"http://127.0.0.1:{srv.server_address[1]}"


class TestProviders(unittest.TestCase):
    def test_credit_balance_exhausted_classified_as_no_credit(self) -> None:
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
            self.assertNotIn("CANARY_PROMPT_WORDS", err.reason)

    def test_gemini_success_and_usage(self) -> None:
        def handler(path, body, headers):
            self.assertEqual(path, "/v1beta/decisions")
            self.assertEqual(headers.get("x-goog-api-key"), "gem-key")
            return 200, {
                "answers": {
                    "is_cmd": {"type": "noul", "noul": 0.9, "confidence": 0.95},
                    "app": {"type": "choice", "choice": "clock", "probabilities": {"clock": 0.85, "notes": 0.15}},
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
            self.assertEqual(res.answers[1].choice, "clock")
            self.assertEqual(res.answers[2].score, 0.2)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_gemini_malformed_and_timeout(self) -> None:
        srv_bad, base_bad = _start(lambda _p, _b, _h: (200, "not-json"))
        try:
            prov = GeminiDecisionsProvider("gemini-paid", base_url=base_bad)
            with self.assertRaises(ProviderError) as ctx:
                prov.decide("k", [Question("q", "predicate", "?")], text="hi")
            self.assertEqual(ctx.exception.code, "malformed")
        finally:
            srv_bad.shutdown()
            srv_bad.server_close()

        def slow(_p, _b, _h):
            time.sleep(0.5)
            return 200, {"answers": {}}

        srv_slow, base_slow = _start(slow)
        try:
            prov = GeminiDecisionsProvider("gemini-paid", base_url=base_slow)
            with self.assertRaises(ProviderError) as ctx:
                prov.decide("k", [Question("q", "predicate", "?")], text="hi", timeout_s=0.1)
            self.assertEqual(ctx.exception.code, "timeout")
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

    def test_gpt_live_and_hangup_and_no_credit(self) -> None:
        def handler(path, body, headers):
            if path == "/v1/live/sessions":
                if headers.get("authorization") == "Bearer empty-key":
                    return 429, {"error": {"code": "credit_balance_exhausted", "type": "billing"}}
                return 201, {
                    "session": {"id": "sess_123"},
                    "transport": {"type": "webrtc", "sdp": "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n"},
                }
            if path == "/v1/live/sessions/sess_123/hangup":
                return 200, {"ended": True}
            if path == "/v1/realtime/client_secrets":
                return 200, {"value": "ek_fake_secret", "expires_at": 1800000000}
            return 404, {}

        srv, base = _start(handler)
        try:
            live = OpenAIGptLiveProvider(base_url=f"{base}/v1")
            created = live.create_webrtc_session("ok-key", "v=0\r\nsdp-offer\r\n", instructions="Be brief.")
            self.assertEqual(created.session_id, "sess_123")
            self.assertTrue(created.sdp_answer.startswith("v=0"))
            self.assertEqual(live.hangup_session("ok-key", "sess_123"), "confirmed")

            with self.assertRaises(ProviderError) as ctx:
                live.create_webrtc_session("empty-key", "v=0\r\nsdp-offer\r\n")
            self.assertEqual(ctx.exception.code, "no_credit")

            rt = OpenAIRealtimeProvider(base_url=f"{base}/v1")
            secret = rt.create_client_secret("ok-key", ttl_seconds=60)
            self.assertEqual(secret.value, "ek_fake_secret")
            self.assertEqual(secret.expires_at, 1800000000)
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
