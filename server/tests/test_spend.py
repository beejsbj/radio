"""Tests for persistent spending limits, locking, corruption refusal, and open session tracking."""

from __future__ import annotations

import stat
import tempfile
import threading
import unittest
from pathlib import Path

from radio_model_service.spend import (
    CorruptStateError,
    DEFAULT_DECISION_LIMIT_USD,
    DEFAULT_LIVE_LIMIT_USD,
    SpendLimitExceeded,
    StateStore,
    estimate_decision_cost,
    estimate_live_cost,
)


class TestSpend(unittest.TestCase):
    def test_default_limits(self) -> None:
        self.assertLessEqual(DEFAULT_LIVE_LIMIT_USD, 10.0)
        self.assertEqual(DEFAULT_DECISION_LIMIT_USD, 1.0)

    def test_existing_parent_dir_permissions_not_changed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            existing = Path(tmp) / "shared"
            existing.mkdir(mode=0o755)
            existing.chmod(0o755)
            store = StateStore(existing / "state.json")
            res = store.reserve("decision", "jev", 0.01)
            store.settle(res, 0.01)
            self.assertEqual(stat.S_IMODE(existing.stat().st_mode), 0o755)

            created = Path(tmp) / "new-private"
            StateStore(created / "state.json")
            self.assertEqual(stat.S_IMODE(created.stat().st_mode), 0o700)

    def test_spend_sessions_and_provider_state_survive_restart(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            store1 = StateStore(path, live_limit_usd=1.0, decision_limit_usd=0.5, total_limit_usd=1.5)
            res = store1.reserve("live", "openai-live", 0.4)
            store1.attach_session(res, session_id="sess_persist", started_at=1700000000.0, deadline_at=1700000300.0)
            store1.record_provider_result("gemini-paid", state="ready", reason="ok", latency_ms=111, at=1700000000.0)

            mode = stat.S_IMODE(path.stat().st_mode)
            self.assertEqual(mode, 0o600)

            # Simulate process restart with a fresh StateStore reading the same file.
            store2 = StateStore(path, live_limit_usd=1.0, decision_limit_usd=0.5, total_limit_usd=1.5)
            open_sessions = store2.open_session_reservations()
            self.assertEqual(len(open_sessions), 1)
            self.assertEqual(open_sessions[0].session_id, "sess_persist")
            self.assertEqual(open_sessions[0].deadline_at, 1700000300.0)
            self.assertAlmostEqual(store2.spend_snapshot()["live"]["reserved_usd"], 0.4)
            rec = store2.get_provider_record("gemini-paid")
            assert rec is not None
            self.assertEqual(rec["state"], "ready")
            self.assertEqual(rec["last_real_call_at"], "2023-11-14T22:13:20Z")

    def test_corrupt_state_file_refuses_to_start(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            path.write_text("{not valid json", encoding="utf-8")
            with self.assertRaises(CorruptStateError):
                StateStore(path)

            path.write_text('{"spent_usd": {"live": -1.0, "decision": 0.0}}', encoding="utf-8")
            with self.assertRaises(CorruptStateError):
                StateStore(path)

            path.write_text('{"spent_usd": {"live": "bad", "decision": 0.0}}', encoding="utf-8")
            with self.assertRaises(CorruptStateError):
                StateStore(path)

    def test_two_instances_do_not_erase_each_others_spend(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            a = StateStore(path, live_limit_usd=10.0, decision_limit_usd=1.0, total_limit_usd=11.0)
            b = StateStore(path, live_limit_usd=10.0, decision_limit_usd=1.0, total_limit_usd=11.0)
            r1 = a.reserve("decision", "jev", 0.25)
            a.settle(r1, 0.25)
            r2 = b.reserve("decision", "jev", 0.30)
            b.settle(r2, 0.30)
            snap = a.spend_snapshot()
            self.assertAlmostEqual(snap["decision"]["spent_usd"], 0.55)
            self.assertEqual(snap["decision"]["calls"], 2)

    def test_concurrent_reservations_never_exceed_limit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            store = StateStore(path, live_limit_usd=1.0, decision_limit_usd=1.0, total_limit_usd=1.0)
            barrier = threading.Barrier(8)
            succeeded: list[str] = []
            rejected = 0
            guard = threading.Lock()

            def worker():
                nonlocal rejected
                barrier.wait()
                try:
                    res = store.reserve("live", "openai-live", 0.4)
                except SpendLimitExceeded:
                    with guard:
                        rejected += 1
                    return
                with guard:
                    succeeded.append(res.id)

            threads = [threading.Thread(target=worker) for _ in range(8)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=5)

            self.assertEqual(len(succeeded), 2)
            self.assertEqual(rejected, 6)
            self.assertAlmostEqual(store.spend_snapshot()["live"]["reserved_usd"], 0.8)

    def test_refuses_past_limit(self) -> None:
        store = StateStore(live_limit_usd=1.0, decision_limit_usd=0.5, total_limit_usd=1.2)
        res = store.reserve("live", "openai-live", 0.8)
        with self.assertRaises(SpendLimitExceeded):
            store.reserve("live", "openai-live", 0.3)
        store.settle(res, 0.8)
        with self.assertRaises(SpendLimitExceeded) as ctx:
            store.reserve("decision", "gemini-paid", 0.45)
        self.assertEqual(ctx.exception.category, "total")

    def test_estimates_high_when_usage_unknown(self) -> None:
        unknown = estimate_decision_cost("gemini-paid", payload_bytes=200, input_tokens=None)
        known = estimate_decision_cost("gemini-paid", payload_bytes=200, input_tokens=100)
        self.assertGreater(unknown, known)
        self.assertGreaterEqual(estimate_live_cost(1.0), 0.05)
        self.assertAlmostEqual(estimate_live_cost(60.0), 0.10)


if __name__ == "__main__":
    unittest.main()
