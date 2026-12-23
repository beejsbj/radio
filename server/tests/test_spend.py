"""Tests for persistent spending limits and provider state storage."""

from __future__ import annotations

import stat
import tempfile
import unittest
from pathlib import Path

from radio_model_service.spend import (
    DEFAULT_LIVE_LIMIT_USD,
    SpendLimitExceeded,
    StateStore,
    estimate_decision_cost,
    estimate_live_cost,
)


class TestSpend(unittest.TestCase):
    def test_default_live_limit_is_at_most_ten_dollars(self) -> None:
        self.assertLessEqual(DEFAULT_LIVE_LIMIT_USD, 10.0)

    def test_spend_and_provider_state_survive_restart(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            store1 = StateStore(path, live_limit_usd=1.0, decision_limit_usd=0.5, total_limit_usd=1.5)
            res = store1.reserve("live", "openai-live", 0.4)
            store1.settle(res, 0.35)
            store1.record_provider_result("gemini-paid", state="ready", reason="ok", latency_ms=111, at=1700000000.0)

            mode = stat.S_IMODE(path.stat().st_mode)
            self.assertEqual(mode, 0o600)

            # Simulate process restart with a fresh StateStore reading the same file.
            store2 = StateStore(path, live_limit_usd=1.0, decision_limit_usd=0.5, total_limit_usd=1.5)
            snap = store2.spend_snapshot()
            self.assertAlmostEqual(snap["live"]["spent_usd"], 0.35)
            self.assertAlmostEqual(snap["live"]["remaining_usd"], 0.65)
            rec = store2.get_provider_record("gemini-paid")
            assert rec is not None
            self.assertEqual(rec["state"], "ready")
            self.assertEqual(rec["last_real_call_at"], "2023-11-14T22:13:20Z")

    def test_refuses_past_limit(self) -> None:
        store = StateStore(live_limit_usd=1.0, decision_limit_usd=0.5, total_limit_usd=1.2)
        res = store.reserve("live", "openai-live", 0.8)
        with self.assertRaises(SpendLimitExceeded):
            store.reserve("live", "openai-live", 0.3)
        store.settle(res, 0.8)
        # Decision cap is 0.5, total remaining is only 0.4.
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
