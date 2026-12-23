"""End-to-end HTTP server tests: auth refusal, private bind guard, and log/stderr privacy."""

from __future__ import annotations

import contextlib
import io
import json
import logging
import threading
import unittest
import urllib.error
import urllib.request

from radio_model_service.http_server import RadioHTTPServer, is_private_bind_host
from radio_model_service.providers import DecisionResult, LiveSessionResult, ProviderError, RealtimeSecretResult
from radio_model_service.secrets import SecretSpec, SecretStore
from radio_model_service.service import ModelService
from radio_model_service.spend import StateStore
from radio_model_service.types import Answer


class _FakeAdapter:
    name = "gemini-paid"
    model = "fake-decider"
    trains_on_input = False

    def __init__(self, fail_with: ProviderError | None = None):
        self.fail_with = fail_with

    def decide(self, key, questions, *, text="", images=(), state=None, timeout_s=2.0):
        if self.fail_with:
            raise self.fail_with
        return DecisionResult(
            answers=[Answer(name=q.name, kind=q.kind, probability=0.9, backend=self.name) for q in questions],
            model=self.model,
            input_tokens=42,
            payload_bytes=len(text) + 10,
        )


class _FakeLive:
    name = "openai-live"
    model = "gpt-live-1.1"

    def create_webrtc_session(self, key, sdp_offer, **kwargs):
        return LiveSessionResult(session_id="sess_http_1", sdp_answer="v=0\r\nSECRET_ANSWER\r\n", model=self.model, raw_session={})

    def hangup_session(self, key, session_id, **kwargs):
        return "confirmed"


class _FakeRealtime:
    name = "openai-realtime"
    model = "gpt-realtime-2.1"

    def create_client_secret(self, key, **kwargs):
        return RealtimeSecretResult(
            value="ek_CANARY_EPHEMERAL_SECRET",
            expires_at=1800000060,
            model=self.model,
            url="wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1",
        )


def _request(url: str, *, method: str = "GET", body: dict | None = None, headers: dict[str, str] | None = None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8")), dict(resp.headers)
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, json.loads(exc.read().decode("utf-8")), dict(exc.headers)
        finally:
            exc.close()


class TestHTTPServer(unittest.TestCase):
    def test_private_bind_guard(self) -> None:
        self.assertTrue(is_private_bind_host("127.0.0.1"))
        self.assertTrue(is_private_bind_host("::1"))
        self.assertTrue(is_private_bind_host("100.64.1.2"))
        self.assertTrue(is_private_bind_host("192.168.1.10"))
        self.assertFalse(is_private_bind_host("0.0.0.0"))
        self.assertFalse(is_private_bind_host("::"))
        self.assertFalse(is_private_bind_host(""))
        self.assertFalse(is_private_bind_host("198.51.100.1"))

        svc = ModelService(secrets=SecretStore(environ={}), state=StateStore())
        with self.assertRaises(ValueError):
            RadioHTTPServer(("0.0.0.0", 0), svc, lambda: {})

    def test_auth_required_and_logs_and_stderr_contain_no_keys_or_words(self) -> None:
        client_key = "RADIO_CANARY_CLIENT_KEY_9876"
        gem_key = "GEMINI_CANARY_PROVIDER_KEY_6543"
        oa_key = "OPENAI_CANARY_PROVIDER_KEY_3210"
        prompt_word = "ZEBRA_MARZIPAN_CANARY_UTTERANCE"
        sdp_word = "CANARY_SDP_SECRET_OFFER"

        svc = ModelService(
            secrets=SecretStore(environ={"GEMINI_API_KEY": gem_key, "COCKPIT_LIVE_OPENAI_KEY": oa_key}),
            state=StateStore(live_limit_usd=10.0, decision_limit_usd=1.0, total_limit_usd=11.0),
            decision_providers={"gemini-paid": _FakeAdapter()},
            secret_specs={
                "gemini-paid": SecretSpec(env_vars=("GEMINI_API_KEY",)),
                "openai": SecretSpec(env_vars=("COCKPIT_LIVE_OPENAI_KEY",)),
            },
            decision_chain=("gemini-paid",),
            live_provider=_FakeLive(),
            realtime_provider=_FakeRealtime(),
        )
        server = RadioHTTPServer(("127.0.0.1", 0), svc, lambda: {"s10-test": client_key})
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        base = f"http://127.0.0.1:{server.server_address[1]}"
        auth = {"Authorization": f"Bearer {client_key}"}
        stderr_buf = io.StringIO()

        try:
            with contextlib.redirect_stderr(stderr_buf), self.assertLogs("radio_model_service", level=logging.INFO) as captured:
                status, data, _ = _request(f"{base}/healthz")
                self.assertEqual(status, 200)
                self.assertTrue(data["ok"])

                for path, method in (
                    ("/v1/providers", "GET"),
                    ("/v1/spend", "GET"),
                    ("/v1/decisions", "POST"),
                    ("/v1/live/sessions", "POST"),
                    ("/v1/live/sessions/sess_http_1/hangup", "POST"),
                    ("/v1/realtime/client_secrets", "POST"),
                ):
                    s1, _, _ = _request(f"{base}{path}", method=method, body={} if method == "POST" else None)
                    s2, _, _ = _request(
                        f"{base}{path}",
                        method=method,
                        body={} if method == "POST" else None,
                        headers={"Authorization": "Bearer WRONG_CANARY_KEY"},
                    )
                    self.assertEqual(s1, 401, path)
                    self.assertEqual(s2, 401, path)

                s, body, hdrs = _request(
                    f"{base}/v1/decisions?leak={prompt_word}",
                    method="POST",
                    headers=auth,
                    body={
                        "text": f"Please remember {prompt_word}",
                        "words_only": True,
                        "questions": [{"name": "is_note", "kind": "predicate", "instructions": f"Mentions {prompt_word}?"}],
                    },
                )
                self.assertEqual(s, 200)
                self.assertEqual(hdrs.get("Cache-Control"), "no-store")
                self.assertEqual(body["provider"], "gemini-paid")
                self.assertEqual(body["answers"][0]["probability"], 0.9)

                s, live_body, _ = _request(
                    f"{base}/v1/live/sessions",
                    method="POST",
                    headers=auth,
                    body={"sdp": f"v=0\r\n{sdp_word}\r\n", "instructions": prompt_word},
                )
                self.assertEqual(s, 201)
                self.assertEqual(live_body["session"]["id"], "sess_http_1")

                # First and second hangups must return quickly without deadlock.
                s, hang_body, _ = _request(f"{base}/v1/live/sessions/sess_http_1/hangup", method="POST", headers=auth, body={})
                self.assertEqual(s, 200)
                self.assertTrue(hang_body["ended"])
                s, hang_body2, _ = _request(f"{base}/v1/live/sessions/sess_http_1/hangup", method="POST", headers=auth, body={})
                self.assertEqual(s, 200)
                self.assertEqual(hang_body2["upstream_outcome"], "already_ended")

                # Realtime enforces fixed 60 s TTL and configured model.
                s, _, _ = _request(
                    f"{base}/v1/realtime/client_secrets",
                    method="POST",
                    headers=auth,
                    body={"ttl_seconds": 300},
                )
                self.assertEqual(s, 400)
                s, rt_body, rt_hdrs = _request(
                    f"{base}/v1/realtime/client_secrets",
                    method="POST",
                    headers=auth,
                    body={"instructions": prompt_word, "ttl_seconds": 60},
                )
                self.assertEqual(s, 200)
                self.assertEqual(rt_hdrs.get("Cache-Control"), "no-store")
                self.assertEqual(rt_body["credential"], "ek_CANARY_EPHEMERAL_SECRET")

                s, prov_body, _ = _request(f"{base}/v1/providers", headers=auth)
                self.assertEqual(s, 200)
                self.assertEqual(prov_body["providers"]["gemini-paid"]["state"], "ready")
                s, spend_body, _ = _request(f"{base}/v1/spend", headers=auth)
                self.assertEqual(s, 200)
                self.assertGreater(spend_body["total"]["spent_usd"], 0.0)

            combined_output = "\n".join(captured.output) + "\n" + stderr_buf.getvalue()
            for forbidden in (
                client_key,
                "WRONG_CANARY_KEY",
                gem_key,
                oa_key,
                prompt_word,
                sdp_word,
                "ek_CANARY_EPHEMERAL_SECRET",
                "SECRET_ANSWER",
            ):
                self.assertNotIn(forbidden, combined_output)
        finally:
            svc.close()
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
