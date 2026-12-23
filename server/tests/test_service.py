"""Tests for ModelService status machine, fallbacks, training guard, and live spend enforcement."""

from __future__ import annotations

import time
import unittest

from radio_model_service.providers import DecisionResult, LiveSessionResult, ProviderError, RealtimeSecretResult
from radio_model_service.secrets import SecretSpec, SecretStore
from radio_model_service.service import ModelService, NoProviderAvailable
from radio_model_service.spend import SpendLimitExceeded, StateStore
from radio_model_service.types import Answer, Question


class FakeDecisionAdapter:
    def __init__(self, name: str, *, behavior=None, model: str = "fake-1", trains_on_input: bool = False):
        self.name = name
        self.model = model
        self.trains_on_input = trains_on_input
        self.behavior = behavior
        self.calls = 0

    def decide(self, key, questions, *, text="", images=(), state=None, timeout_s=10.0):
        self.calls += 1
        if callable(self.behavior):
            return self.behavior(key, questions, text)
        return DecisionResult(
            answers=[Answer(name=q.name, kind=q.kind, probability=0.8, backend=self.name) for q in questions],
            model=self.model,
            input_tokens=100,
            payload_bytes=100,
        )


class FakeLiveProvider:
    name = "openai-live"
    model = "gpt-live-1.1"

    def __init__(self, *, fail: ProviderError | None = None):
        self.fail = fail
        self.hung_up: list[str] = []

    def create_webrtc_session(self, key, sdp_offer, **kwargs):
        if self.fail:
            raise self.fail
        return LiveSessionResult(session_id="sess_abc", sdp_answer="v=0\r\nanswer\r\n", model=self.model, raw_session={})

    def hangup_session(self, key, session_id, **kwargs):
        self.hung_up.append(session_id)
        return "confirmed"


class FakeRealtimeProvider:
    name = "openai-realtime"
    model = "gpt-realtime-2.1"

    def create_client_secret(self, key, **kwargs):
        return RealtimeSecretResult(
            value="ek_test_123",
            expires_at=1800000060,
            model=self.model,
            url="wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1",
        )


class TestService(unittest.TestCase):
    def _make_service(self, environ, *, decision_providers, live_provider=None, state=None, allow_training=False):
        return ModelService(
            secrets=SecretStore(environ=environ),
            state=state or StateStore(live_limit_usd=10.0, decision_limit_usd=5.0, total_limit_usd=15.0),
            decision_providers=decision_providers,
            secret_specs={
                "gemini-paid": SecretSpec(env_vars=("GEMINI_API_KEY",)),
                "jev": SecretSpec(env_vars=("OPENROUTER_API_KEY",)),
                "gemini-free": SecretSpec(env_vars=("DECIDE_GEMINI_API_KEY",)),
                "openai": SecretSpec(env_vars=("OPENAI_API_KEY",)),
            },
            decision_chain=("gemini-paid", "jev", "gemini-free"),
            allow_training=allow_training,
            live_provider=live_provider or FakeLiveProvider(),
            realtime_provider=FakeRealtimeProvider(),
            clock=lambda: 1700000000.0,
        )

    def test_key_alone_never_shows_as_ready(self) -> None:
        svc = self._make_service(
            {"GEMINI_API_KEY": "present", "OPENAI_API_KEY": "present"},
            decision_providers={
                "gemini-paid": FakeDecisionAdapter("gemini-paid"),
                "jev": FakeDecisionAdapter("jev"),
                "gemini-free": FakeDecisionAdapter("gemini-free", trains_on_input=True),
            },
        )
        snap = svc.status_snapshot()["providers"]
        self.assertEqual(snap["gemini-paid"]["state"], "not_checked")
        self.assertIsNone(snap["gemini-paid"]["last_real_call_at"])
        self.assertEqual(snap["jev"]["state"], "no_key")
        self.assertEqual(snap["gemini-free"]["state"], "no_key")
        self.assertEqual(snap["openai-live"]["state"], "not_checked")
        self.assertEqual(snap["openai-realtime"]["state"], "not_checked")

    def test_fallback_covers_no_credit_timeout_malformed_and_success(self) -> None:
        def no_credit(_k, _q, _t):
            raise ProviderError("no_credit", "credit_balance_exhausted")

        p1 = FakeDecisionAdapter("gemini-paid", behavior=no_credit)
        p2 = FakeDecisionAdapter("jev")
        p3 = FakeDecisionAdapter("gemini-free", trains_on_input=True)
        svc = self._make_service(
            {"GEMINI_API_KEY": "k1", "OPENROUTER_API_KEY": "k2", "DECIDE_GEMINI_API_KEY": "k3"},
            decision_providers={"gemini-paid": p1, "jev": p2, "gemini-free": p3},
        )
        res = svc.decide([Question("ok", "predicate", "?")], text="Open clock")
        self.assertEqual(res["provider"], "jev")
        snap = svc.status_snapshot()["providers"]
        self.assertEqual(snap["gemini-paid"]["state"], "no_credit")
        self.assertIsNotNone(snap["gemini-paid"]["last_real_call_at"])
        self.assertEqual(snap["jev"]["state"], "ready")
        self.assertIsNotNone(snap["jev"]["last_real_call_at"])
        self.assertEqual(p3.calls, 0)  # training provider never receives traffic by default

    def test_timeout_and_malformed_mark_failing(self) -> None:
        def boom_timeout(_k, _q, _t):
            raise ProviderError("timeout", "request timed out")

        def boom_malformed(_k, _q, _t):
            raise ProviderError("malformed", "bad json")

        svc = self._make_service(
            {"GEMINI_API_KEY": "k1", "OPENROUTER_API_KEY": "k2"},
            decision_providers={
                "gemini-paid": FakeDecisionAdapter("gemini-paid", behavior=boom_timeout),
                "jev": FakeDecisionAdapter("jev", behavior=boom_malformed),
            },
        )
        with self.assertRaises(NoProviderAvailable) as ctx:
            svc.decide([Question("ok", "predicate", "?")], text="Hello")
        self.assertEqual([a["outcome"] for a in ctx.exception.attempts], ["timeout", "malformed"])
        snap = svc.status_snapshot()["providers"]
        self.assertEqual(snap["gemini-paid"]["state"], "failing")
        self.assertEqual(snap["jev"]["state"], "failing")
        # Timeout retained its conservative estimate.
        self.assertGreater(svc.spend_snapshot()["decision"]["spent_usd"], 0.0)

    def test_training_provider_blocked_unless_explicitly_enabled(self) -> None:
        p_free = FakeDecisionAdapter("gemini-free", trains_on_input=True)
        svc = self._make_service(
            {"DECIDE_GEMINI_API_KEY": "k3"},
            decision_providers={"gemini-free": p_free},
            allow_training=False,
        )
        with self.assertRaises(NoProviderAvailable):
            svc.decide([Question("ok", "predicate", "?")], text="Private line", provider="gemini-free", allow_training=True)
        self.assertEqual(p_free.calls, 0)

    def test_live_session_hangup_and_spend_limit(self) -> None:
        live = FakeLiveProvider()
        state = StateStore(live_limit_usd=0.20, decision_limit_usd=1.0, total_limit_usd=1.2)
        svc = self._make_service(
            {"OPENAI_API_KEY": "oa"},
            decision_providers={},
            live_provider=live,
            state=state,
        )
        created = svc.create_live_session("v=0\r\noffer\r\n", max_seconds=300)
        # Budget only allows 120 seconds at $0.10/min.
        self.assertEqual(created["max_seconds"], 120)
        with self.assertRaises(SpendLimitExceeded):
            svc.create_live_session("v=0\r\noffer2\r\n", max_seconds=60)
        ended = svc.hangup_live_session("sess_abc")
        self.assertTrue(ended["ended"])
        self.assertEqual(ended["upstream_outcome"], "confirmed")
        self.assertEqual(live.hung_up, ["sess_abc"])
        svc.close()

    def test_auto_hangup_ends_active_session_at_limit(self) -> None:
        live = FakeLiveProvider()
        svc = self._make_service({"OPENAI_API_KEY": "oa"}, decision_providers={}, live_provider=live)
        created = svc.create_live_session("v=0\r\noffer\r\n", max_seconds=60)
        self.assertEqual(svc.spend_snapshot()["active_live_sessions"], 1)
        svc._auto_hangup(created["session"]["id"])
        self.assertEqual(svc.spend_snapshot()["active_live_sessions"], 0)
        self.assertEqual(live.hung_up, ["sess_abc"])
        svc.close()

    def test_live_no_credit_returns_402_and_marks_no_credit(self) -> None:
        live = FakeLiveProvider(fail=ProviderError("no_credit", "credit_balance_exhausted", status=429))
        svc = self._make_service({"OPENAI_API_KEY": "oa"}, decision_providers={}, live_provider=live)
        with self.assertRaises(NoProviderAvailable) as ctx:
            svc.create_live_session("v=0\r\noffer\r\n")
        self.assertEqual(ctx.exception.status, 402)
        self.assertEqual(svc.status_snapshot()["providers"]["openai-live"]["state"], "no_credit")

    def test_realtime_secret_mint_and_spend_tracking(self) -> None:
        svc = self._make_service({"OPENAI_API_KEY": "oa"}, decision_providers={})
        out = svc.create_realtime_secret(ttl_seconds=60)
        self.assertEqual(out["credential"], "ek_test_123")
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["spent_usd"], 0.50)
        self.assertEqual(svc.status_snapshot()["providers"]["openai-realtime"]["state"], "ready")


if __name__ == "__main__":
    unittest.main()
