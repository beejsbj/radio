"""Tests for ModelService: deadlock-free hangup, recovery, timer, free-tier words_only, cooldown, limits."""

from __future__ import annotations

import base64
import tempfile
import threading
import time
import unittest
from pathlib import Path

from radio_model_service.providers import DecisionResult, LiveSessionResult, ProviderError, RealtimeSecretResult
from radio_model_service.secrets import SecretSpec, SecretStore
from radio_model_service.service import ModelService, NoProviderAvailable
from radio_model_service.spend import SpendLimitExceeded, StateStore
from radio_model_service.types import Answer, ImageInput, Question, ValidationError, parse_questions


class FakeDecisionAdapter:
    def __init__(self, name: str, *, behavior=None, model: str = "fake-1", trains_on_input: bool = False):
        self.name = name
        self.model = model
        self.trains_on_input = trains_on_input
        self.behavior = behavior
        self.calls = 0
        self.last_call: dict | None = None

    def decide(self, key, questions, *, text="", images=(), state=None, timeout_s=2.0):
        self.calls += 1
        self.last_call = {"text": text, "images": images, "state": state, "timeout_s": timeout_s, "questions": questions}
        if callable(self.behavior):
            return self.behavior(key, questions, text, timeout_s)
        return DecisionResult(
            answers=[Answer(name=q.name, kind=q.kind, probability=0.8, backend=self.name) for q in questions],
            model=self.model,
            input_tokens=100,
            payload_bytes=100,
        )


class FakeLiveProvider:
    name = "openai-live"
    model = "gpt-live-1.1"

    def __init__(self, *, fail: ProviderError | None = None, hangup_outcome: str = "confirmed"):
        self.fail = fail
        self.hangup_outcome = hangup_outcome
        self.hung_up: list[str] = []
        self.hangup_event = threading.Event()

    def create_webrtc_session(self, key, sdp_offer, **kwargs):
        if self.fail:
            raise self.fail
        return LiveSessionResult(session_id="sess_abc", sdp_answer="v=0\r\nanswer\r\n", model=self.model, raw_session={})

    def hangup_session(self, key, session_id, **kwargs):
        self.hung_up.append(session_id)
        self.hangup_event.set()
        return self.hangup_outcome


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


def _run_with_timeout(fn, timeout_s: float = 2.0):
    box: dict = {}

    def target():
        try:
            box["result"] = fn()
        except BaseException as exc:
            box["exc"] = exc

    t = threading.Thread(target=target, daemon=True)
    t.start()
    t.join(timeout=timeout_s)
    if t.is_alive():
        raise TimeoutError(f"call deadlocked / exceeded {timeout_s}s")
    if "exc" in box:
        raise box["exc"]
    return box["result"]


class TestService(unittest.TestCase):
    def _make_service(
        self,
        environ,
        *,
        decision_providers,
        live_provider=None,
        state=None,
        allow_training=True,
        clock=None,
        monotonic=None,
        no_credit_cooldown_s=300.0,
        decision_timeout_s=2.0,
        decision_deadline_s=5.0,
        max_live_session_s=600,
        hangup_retries=3,
    ):
        return ModelService(
            secrets=SecretStore(environ=environ),
            state=state or StateStore(live_limit_usd=10.0, decision_limit_usd=1.0, total_limit_usd=11.0),
            decision_providers=decision_providers,
            secret_specs={
                "gemini-paid": SecretSpec(env_vars=("GEMINI_API_KEY",)),
                "jev": SecretSpec(env_vars=("OPENROUTER_API_KEY",)),
                "gemini-free": SecretSpec(env_vars=("DECIDE_GEMINI_API_KEY",)),
                "openai": SecretSpec(env_vars=("COCKPIT_LIVE_OPENAI_KEY",)),
            },
            decision_chain=("gemini-paid", "jev", "gemini-free"),
            allow_training=allow_training,
            decision_timeout_s=decision_timeout_s,
            decision_deadline_s=decision_deadline_s,
            no_credit_cooldown_s=no_credit_cooldown_s,
            live_provider=live_provider or FakeLiveProvider(),
            realtime_provider=FakeRealtimeProvider(),
            max_live_session_s=max_live_session_s,
            hangup_retries=hangup_retries,
            hangup_retry_delay_s=0.0,
            clock=clock or (lambda: 1700000000.0),
            monotonic=monotonic or time.monotonic,
        )

    def test_key_alone_never_shows_as_ready(self) -> None:
        svc = self._make_service(
            {"GEMINI_API_KEY": "present", "COCKPIT_LIVE_OPENAI_KEY": "present"},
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

    def test_unknown_and_second_hangup_do_not_deadlock(self) -> None:
        live = FakeLiveProvider()
        svc = self._make_service({"COCKPIT_LIVE_OPENAI_KEY": "oa"}, decision_providers={}, live_provider=live)
        unknown = _run_with_timeout(lambda: svc.hangup_live_session("does-not-exist"), timeout_s=1.0)
        self.assertFalse(unknown["ended"])
        self.assertEqual(unknown["upstream_outcome"], "unknown")

        created = svc.create_live_session("v=0\r\noffer\r\n", max_seconds=60)
        first = _run_with_timeout(lambda: svc.hangup_live_session(created["session"]["id"]), timeout_s=1.0)
        self.assertTrue(first["ended"])
        second = _run_with_timeout(lambda: svc.hangup_live_session(created["session"]["id"]), timeout_s=1.0)
        self.assertTrue(second["ended"])
        self.assertEqual(second["upstream_outcome"], "already_ended")
        svc.close()

    def test_failed_hangup_keeps_session_and_reservation_then_full_charge_on_deadline(self) -> None:
        live = FakeLiveProvider(hangup_outcome="unconfirmed")
        svc = self._make_service(
            {"COCKPIT_LIVE_OPENAI_KEY": "oa"},
            decision_providers={},
            live_provider=live,
            hangup_retries=3,
        )
        created = svc.create_live_session("v=0\r\noffer\r\n", max_seconds=120)
        res = svc.hangup_live_session(created["session"]["id"])
        self.assertFalse(res["ended"])
        self.assertEqual(res["upstream_outcome"], "unconfirmed")
        self.assertEqual(len(live.hung_up), 3)
        # Reservation is still held, not refunded or settled early.
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["reserved_usd"], 0.20)
        self.assertEqual(svc.spend_snapshot()["active_live_sessions"], 1)

        # Deadline forces full reservation charge.
        svc._auto_hangup(created["session"]["id"])
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["reserved_usd"], 0.0)
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["spent_usd"], 0.20)
        svc.close()

    def test_deadline_still_closes_session_after_a_failed_manual_hangup(self) -> None:
        now = [1700000000.0]
        live = FakeLiveProvider(hangup_outcome="unconfirmed")
        svc = self._make_service(
            {"COCKPIT_LIVE_OPENAI_KEY": "oa"}, decision_providers={}, live_provider=live, clock=lambda: now[0]
        )
        created = svc.create_live_session("v=0\r\noffer\r\n", max_seconds=15)
        now[0] += 14.7  # the deadline is 0.3 s away when the hangup fails
        svc.hangup_live_session(created["session"]["id"])
        live.hangup_outcome = "confirmed"
        live.hung_up.clear()
        live.hangup_event.clear()
        self.assertTrue(live.hangup_event.wait(timeout=3), "deadline was lost after a failed hangup")
        time.sleep(0.05)
        self.assertEqual(svc.spend_snapshot()["active_live_sessions"], 0)
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["reserved_usd"], 0.0)
        svc.close()

    def test_real_auto_hangup_timer_fires(self) -> None:
        live = FakeLiveProvider(hangup_outcome="confirmed")
        svc = self._make_service({"COCKPIT_LIVE_OPENAI_KEY": "oa"}, decision_providers={}, live_provider=live)
        svc.create_live_session("v=0\r\noffer\r\n", max_seconds=60, _timer_seconds_override=0.05)
        self.assertTrue(live.hangup_event.wait(timeout=1.5), "auto-hangup timer did not fire")
        self.assertEqual(live.hung_up, ["sess_abc"])
        time.sleep(0.05)
        self.assertEqual(svc.spend_snapshot()["active_live_sessions"], 0)
        svc.close()

    def test_startup_recovery_hangs_up_open_session(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            state1 = StateStore(path, live_limit_usd=5.0, decision_limit_usd=1.0, total_limit_usd=6.0)
            res = state1.reserve("live", "openai-live", 0.30)
            state1.attach_session(res, session_id="sess_orphan", started_at=1700000000.0, deadline_at=1700000180.0)

            live = FakeLiveProvider(hangup_outcome="confirmed")
            svc2 = self._make_service(
                {"COCKPIT_LIVE_OPENAI_KEY": "oa"},
                decision_providers={},
                live_provider=live,
                state=StateStore(path, live_limit_usd=5.0, decision_limit_usd=1.0, total_limit_usd=6.0),
                clock=lambda: 1700000060.0,
            )
            recovered = svc2.recover_open_sessions()
            self.assertEqual(len(recovered), 1)
            self.assertEqual(recovered[0]["session_id"], "sess_orphan")
            self.assertEqual(live.hung_up, ["sess_orphan"])
            self.assertAlmostEqual(svc2.spend_snapshot()["live"]["reserved_usd"], 0.0)
            self.assertAlmostEqual(svc2.spend_snapshot()["live"]["spent_usd"], 0.10)

            # Unconfirmed startup recovery charges full reservation.
            state3 = StateStore(path, live_limit_usd=5.0, decision_limit_usd=1.0, total_limit_usd=6.0)
            res2 = state3.reserve("live", "openai-live", 0.50)
            state3.attach_session(res2, session_id="sess_orphan2", started_at=1700000000.0, deadline_at=1700000300.0)
            live_fail = FakeLiveProvider(hangup_outcome="unconfirmed")
            svc3 = self._make_service(
                {"COCKPIT_LIVE_OPENAI_KEY": "oa"},
                decision_providers={},
                live_provider=live_fail,
                state=StateStore(path, live_limit_usd=5.0, decision_limit_usd=1.0, total_limit_usd=6.0),
            )
            recovered2 = svc3.recover_open_sessions()
            self.assertEqual(recovered2[0]["upstream_outcome"], "unconfirmed")
            self.assertAlmostEqual(recovered2[0]["charged_usd"], 0.50)

    def test_malformed_live_reply_with_session_id_hangs_up_and_keeps_charge(self) -> None:
        live = FakeLiveProvider(
            fail=ProviderError("malformed", "bad sdp", definite_refusal=False, session_id="sess_bad")
        )
        svc = self._make_service({"COCKPIT_LIVE_OPENAI_KEY": "oa"}, decision_providers={}, live_provider=live)
        with self.assertRaises(NoProviderAvailable):
            svc.create_live_session("v=0\r\noffer\r\n", max_seconds=60)
        self.assertEqual(live.hung_up, ["sess_bad"])
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["spent_usd"], 0.10)

    def test_free_tier_words_only_guard(self) -> None:
        p_free = FakeDecisionAdapter("gemini-free", trains_on_input=True)
        svc = self._make_service(
            {"DECIDE_GEMINI_API_KEY": "k3"},
            decision_providers={"gemini-free": p_free},
            allow_training=True,
        )
        q_clean = [Question("cmd", "predicate", "Is this a command?", screen_derived=False)]
        q_screen = [Question("btn", "predicate", "Tap screen button?", screen_derived=True)]
        q_unsaid = parse_questions([{"name": "btn", "kind": "choice", "instructions": "Which?", "options": ["Pay Sam", "Back"]}])
        img = [ImageInput(data=base64.b64encode(b"screen").decode("ascii"), mime_type="image/jpeg")]

        # 1. words_only=False -> skipped
        with self.assertRaises(NoProviderAvailable):
            svc.decide(q_clean, text="Open clock", words_only=False)
        # 2. images present -> skipped
        with self.assertRaises(NoProviderAvailable):
            svc.decide(q_clean, text="Open clock", words_only=True, images=img)
        # 3. non-empty state -> skipped
        with self.assertRaises(NoProviderAvailable):
            svc.decide(q_clean, text="Open clock", words_only=True, state={"screen": "settings"})
        # 4. screen_derived question -> skipped
        with self.assertRaises(NoProviderAvailable):
            svc.decide(q_screen, text="Open clock", words_only=True)
        # 4b. a question that doesn't say where its text came from -> skipped
        with self.assertRaises(NoProviderAvailable):
            svc.decide(q_unsaid, text="Open clock", words_only=True)
        self.assertEqual(p_free.calls, 0)

        # 5. clean words_only=True -> allowed, images=() and state=None passed
        res = svc.decide(q_clean, text="Open clock", words_only=True, state={})
        self.assertEqual(res["provider"], "gemini-free")
        self.assertEqual(p_free.calls, 1)
        assert p_free.last_call is not None
        self.assertEqual(p_free.last_call["images"], ())
        self.assertIsNone(p_free.last_call["state"])

    def test_no_credit_cooldown_and_definite_refusal_vs_server_error(self) -> None:
        now = [1700000000.0]

        def no_credit(_k, _q, _t, _to):
            raise ProviderError("no_credit", "credit_balance_exhausted", definite_refusal=True)

        p1 = FakeDecisionAdapter("gemini-paid", behavior=no_credit)
        p2 = FakeDecisionAdapter("jev")
        svc = self._make_service(
            {"GEMINI_API_KEY": "k1", "OPENROUTER_API_KEY": "k2"},
            decision_providers={"gemini-paid": p1, "jev": p2},
            clock=lambda: now[0],
            no_credit_cooldown_s=300.0,
        )
        svc.decide([Question("ok", "predicate", "?")], text="hi")
        self.assertEqual(p1.calls, 1)
        # Second call within cooldown skips p1 immediately.
        now[0] += 30.0
        svc.decide([Question("ok", "predicate", "?")], text="hi again")
        self.assertEqual(p1.calls, 1)
        # After cooldown, p1 is tried again.
        now[0] += 400.0
        svc.decide([Question("ok", "predicate", "?")], text="hi later")
        self.assertEqual(p1.calls, 2)

        # 5xx / timeout keeps reservation charge; definite 4xx does not.
        p_5xx = FakeDecisionAdapter(
            "gemini-paid",
            behavior=lambda _k, _q, _t, _to: (_ for _ in ()).throw(
                ProviderError("unreachable", "HTTP 500", status=500, definite_refusal=False)
            ),
        )
        svc2 = self._make_service({"GEMINI_API_KEY": "k1"}, decision_providers={"gemini-paid": p_5xx})
        with self.assertRaises(NoProviderAvailable):
            svc2.decide([Question("ok", "predicate", "?")], text="x" * 2000)
        self.assertGreater(svc2.spend_snapshot()["decision"]["spent_usd"], 0.0)

    def test_max_live_session_ceiling_and_realtime_fixed_contract(self) -> None:
        svc = self._make_service(
            {"COCKPIT_LIVE_OPENAI_KEY": "oa"},
            decision_providers={},
            max_live_session_s=180,
        )
        with self.assertRaises(ValidationError):
            svc.create_live_session("v=0\r\noffer\r\n", max_seconds=300)

        with self.assertRaises(ValidationError):
            svc.create_realtime_secret(ttl_seconds=120)
        with self.assertRaises(ValidationError):
            svc.create_realtime_secret(model="some-other-model", ttl_seconds=60)

        out = svc.create_realtime_secret(ttl_seconds=60)
        self.assertEqual(out["ttl_seconds"], 60)
        self.assertEqual(out["model"], "gpt-realtime-2.1")
        self.assertAlmostEqual(svc.spend_snapshot()["live"]["spent_usd"], 0.50)

    def test_overall_decision_deadline_skips_when_budget_exhausted(self) -> None:
        t = [0.0]

        def slow(_k, _q, _t, _to):
            t[0] += 4.95
            raise ProviderError("timeout", "request timed out", definite_refusal=False)

        p1 = FakeDecisionAdapter("gemini-paid", behavior=slow)
        p2 = FakeDecisionAdapter("jev")
        svc = self._make_service(
            {"GEMINI_API_KEY": "k1", "OPENROUTER_API_KEY": "k2"},
            decision_providers={"gemini-paid": p1, "jev": p2},
            monotonic=lambda: t[0],
            decision_timeout_s=2.0,
            decision_deadline_s=5.0,
        )
        with self.assertRaises(NoProviderAvailable) as ctx:
            svc.decide([Question("ok", "predicate", "?")], text="hi")
        self.assertEqual([a["outcome"] for a in ctx.exception.attempts], ["timeout", "no_time"])
        self.assertEqual(p2.calls, 0)

    def test_paid_budget_spent_falls_through_to_free_words_only_but_explicit_402(self) -> None:
        # Item 1
        p_paid = FakeDecisionAdapter("gemini-paid")
        p_free = FakeDecisionAdapter("gemini-free", trains_on_input=True)
        state = StateStore(live_limit_usd=10.0, decision_limit_usd=0.001, total_limit_usd=10.001)
        spent = state.reserve("decision", "gemini-paid", 0.001)
        state.settle(spent, 0.001)
        svc = self._make_service(
            {"GEMINI_API_KEY": "k1", "DECIDE_GEMINI_API_KEY": "k3"},
            decision_providers={"gemini-paid": p_paid, "gemini-free": p_free},
            state=state,
            allow_training=True,
        )
        q = [Question("cmd", "predicate", "Is this a command?", screen_derived=False)]
        res = svc.decide(q, text="Open clock", words_only=True)
        self.assertEqual(res["provider"], "gemini-free")
        self.assertEqual(res["attempts"][0]["outcome"], "spend_limit_reached")
        with self.assertRaises(SpendLimitExceeded):
            svc.decide(q, text="Open clock", provider="gemini-paid", words_only=True)

    def test_bad_key_refresh_does_not_block_decision(self) -> None:
        # Item 2
        started = threading.Event()
        release = threading.Event()

        def slow_bws(_cmd, _timeout):
            started.set()
            release.wait(timeout=2.0)
            return '[{"key": "GEMINI_API_KEY", "value": "rotated"}]'

        store = SecretStore(
            environ={},
            bws_projects={"hermes": "p1"},
            bws_runner=lambda _c, _t: '[{"key": "GEMINI_API_KEY", "value": "initial"}]',
        )
        store.preload_projects()
        store._bws_runner = slow_bws

        p_bad = FakeDecisionAdapter(
            "gemini-paid",
            behavior=lambda _k, _q, _t, _to: (_ for _ in ()).throw(
                ProviderError("bad_key", "HTTP 401", status=401, definite_refusal=True)
            ),
        )
        svc = ModelService(
            secrets=store,
            state=StateStore(live_limit_usd=10.0, decision_limit_usd=1.0, total_limit_usd=11.0),
            decision_providers={"gemini-paid": p_bad},
            secret_specs={"gemini-paid": SecretSpec(bws_project="hermes", bws_key="GEMINI_API_KEY")},
            decision_chain=("gemini-paid",),
        )
        t0 = time.monotonic()
        with self.assertRaises(NoProviderAvailable):
            svc.decide([Question("ok", "predicate", "?", screen_derived=False)], text="hi")
        elapsed = time.monotonic() - t0
        self.assertLess(elapsed, 0.5, "decision blocked waiting on BWS refresh")
        self.assertTrue(started.wait(timeout=1.0))
        release.set()

    def test_orphan_without_session_id_settled_but_live_probe_kept(self) -> None:
        # Item 4
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            state = StateStore(path, live_limit_usd=5.0, decision_limit_usd=1.0, total_limit_usd=6.0)
            dead_res = state.reserve("live", "openai-live", 0.30)
            alive_res = state.reserve("decision", "jev", 0.15)
            # Mark dead_res with a nonexistent PID and alive_res with a still-running child PID (via parent).
            import json
            raw = json.loads(path.read_text("utf-8"))
            raw["reservations"][dead_res.id]["pid"] = 999999999
            raw["reservations"][alive_res.id]["pid"] = 1  # init/launchd is always alive, different from our PID
            path.write_text(json.dumps(raw), encoding="utf-8")

            svc = self._make_service(
                {"COCKPIT_LIVE_OPENAI_KEY": "oa"},
                decision_providers={},
                state=StateStore(path, live_limit_usd=5.0, decision_limit_usd=1.0, total_limit_usd=6.0),
            )
            recovered = svc.recover_open_sessions()
            ids = [r.get("reservation_id") for r in recovered]
            self.assertIn(dead_res.id, ids)
            self.assertNotIn(alive_res.id, ids)
            snap = svc.spend_snapshot()
            self.assertAlmostEqual(snap["live"]["spent_usd"], 0.30)
            self.assertAlmostEqual(snap["decision"]["reserved_usd"], 0.15)

    def test_live_refuses_balance_below_minimum_charge(self) -> None:
        # Item 5: at $0.10/min, $0.04 allows 24 s (>= 15 s) but is below LIVE_MIN_SESSION_CHARGE_USD ($0.05).
        state = StateStore(live_limit_usd=0.04, decision_limit_usd=1.0, total_limit_usd=1.04)
        svc = self._make_service({"COCKPIT_LIVE_OPENAI_KEY": "oa"}, decision_providers={}, state=state)
        with self.assertRaises(SpendLimitExceeded):
            svc.create_live_session("v=0\r\noffer\r\n", max_seconds=60)

    def test_live_timer_delay_uses_remaining_lifetime_after_create(self) -> None:
        # Item 6
        now = [1700000000.0]

        class _SlowCreateLive(FakeLiveProvider):
            def create_webrtc_session(self, key, sdp_offer, **kwargs):
                now[0] += 14.95  # creation itself consumed 14.95 s of the 15 s window
                return super().create_webrtc_session(key, sdp_offer, **kwargs)

        live = _SlowCreateLive()
        svc = self._make_service(
            {"COCKPIT_LIVE_OPENAI_KEY": "oa"},
            decision_providers={},
            live_provider=live,
            clock=lambda: now[0],
        )
        svc.create_live_session("v=0\r\noffer\r\n", max_seconds=15)
        self.assertTrue(live.hangup_event.wait(timeout=1.0), "timer did not account for time spent creating session")
        svc.close()


if __name__ == "__main__":
    unittest.main()
