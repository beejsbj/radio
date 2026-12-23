"""Persistent spending ledger and provider state store.

Survives restarts via atomic JSON writes (temp file + fsync + os.replace, mode 0600).
When exact cost is unknown, estimates high so limits fail closed.
"""

from __future__ import annotations

import json
import math
import os
import tempfile
import threading
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

DEFAULT_LIVE_LIMIT_USD = 10.0
DEFAULT_DECISION_LIMIT_USD = 5.0
DEFAULT_TOTAL_LIMIT_USD = 15.0

# Conservative (high-side) rates used for reservations and unknown usage.
# Published GPT-Live rates: ~$0.05/min audio, ~$0.07/min audio+video (+15s init).
LIVE_ESTIMATE_USD_PER_MIN = 0.10
LIVE_MIN_SESSION_CHARGE_USD = 0.05
# Realtime client secret: server doesn't observe exact session length, so reserve high.
REALTIME_SECRET_ESTIMATE_USD = 0.50
# Decision APIs: published rates are ~$0.04-$0.10 / 1M input tokens, $0 output.
# Estimate conservatively high when usage is reported or missing.
DECISION_UNKNOWN_ESTIMATE_USD = 0.005
DECISION_RATE_PER_MILLION_TOKENS = {
    "gemini-paid": 0.50,
    "gemini-free": 0.0,
    "jev": 0.50,
    "typesafe-direct": 0.50,
    "openai-decisions": 2.00,
}

PROVIDER_STATES = ("ready", "no_key", "no_credit", "failing", "not_checked")


class SpendLimitExceeded(RuntimeError):
    """Raised when a call would exceed the configured spending limit."""

    def __init__(self, category: str, remaining_usd: float, required_usd: float) -> None:
        super().__init__(f"{category} spending limit reached")
        self.category = category
        self.remaining_usd = round(max(0.0, remaining_usd), 6)
        self.required_usd = round(required_usd, 6)


@dataclass(frozen=True)
class Reservation:
    id: str
    category: str  # "live" | "decision"
    provider: str
    amount_usd: float


def utc_now_iso(ts: float | None = None) -> str:
    value = time.time() if ts is None else ts
    return datetime.fromtimestamp(value, timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def estimate_decision_cost(
    provider: str,
    payload_bytes: int,
    input_tokens: int | None = None,
) -> float:
    """High-side USD estimate for a single decision call."""
    rate = DECISION_RATE_PER_MILLION_TOKENS.get(provider, 2.00)
    if rate == 0.0:
        return 0.0
    if input_tokens is not None and input_tokens > 0:
        cost = (input_tokens / 1_000_000.0) * rate
        return round(max(0.0001, cost), 6)
    # Unknown token count: assume generous 1 token per 2 bytes, min 500 tokens, and floor at $0.005.
    approx_tokens = max(500, payload_bytes // 2)
    cost = (approx_tokens / 1_000_000.0) * rate
    return round(max(DECISION_UNKNOWN_ESTIMATE_USD, cost), 6)


def estimate_live_cost(duration_seconds: float, *, rate_per_min: float = LIVE_ESTIMATE_USD_PER_MIN) -> float:
    """High-side USD estimate for a GPT-Live session duration."""
    if duration_seconds <= 0:
        return LIVE_MIN_SESSION_CHARGE_USD
    billable_seconds = max(15.0, duration_seconds)
    cost = (billable_seconds / 60.0) * rate_per_min
    return round(max(LIVE_MIN_SESSION_CHARGE_USD, cost), 6)


def reserve_live_amount(max_seconds: int, *, rate_per_min: float = LIVE_ESTIMATE_USD_PER_MIN) -> float:
    minutes = max(1, math.ceil(max_seconds / 60.0))
    return round(minutes * rate_per_min, 6)


class StateStore:
    """Persists running spend totals, open reservations, and last provider probe outcomes."""

    def __init__(
        self,
        path: Path | str | None = None,
        *,
        live_limit_usd: float = DEFAULT_LIVE_LIMIT_USD,
        decision_limit_usd: float = DEFAULT_DECISION_LIMIT_USD,
        total_limit_usd: float = DEFAULT_TOTAL_LIMIT_USD,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self.path = Path(path) if path else None
        self.live_limit_usd = float(live_limit_usd)
        self.decision_limit_usd = float(decision_limit_usd)
        self.total_limit_usd = float(total_limit_usd)
        self._clock = clock
        self._lock = threading.Lock()
        self._state: dict[str, Any] = {
            "version": 1,
            "spent_usd": {"live": 0.0, "decision": 0.0},
            "reservations": {},
            "providers": {},
            "call_counts": {"live": 0, "decision": 0},
            "updated_at": utc_now_iso(self._clock()),
        }
        if self.path is not None:
            self._load()

    def _load(self) -> None:
        assert self.path is not None
        if not self.path.is_file():
            return
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        if not isinstance(data, dict):
            return
        spent = data.get("spent_usd")
        if isinstance(spent, dict):
            self._state["spent_usd"]["live"] = float(spent.get("live", 0.0) or 0.0)
            self._state["spent_usd"]["decision"] = float(spent.get("decision", 0.0) or 0.0)
        reservations = data.get("reservations")
        if isinstance(reservations, dict):
            self._state["reservations"] = {
                str(k): {
                    "category": str(v.get("category", "live")),
                    "provider": str(v.get("provider", "")),
                    "amount_usd": float(v.get("amount_usd", 0.0) or 0.0),
                    "created_at": str(v.get("created_at", "")),
                }
                for k, v in reservations.items()
                if isinstance(v, dict)
            }
        providers = data.get("providers")
        if isinstance(providers, dict):
            self._state["providers"] = {
                str(k): dict(v) for k, v in providers.items() if isinstance(v, dict)
            }
        counts = data.get("call_counts")
        if isinstance(counts, dict):
            self._state["call_counts"]["live"] = int(counts.get("live", 0) or 0)
            self._state["call_counts"]["decision"] = int(counts.get("decision", 0) or 0)
        if isinstance(data.get("updated_at"), str):
            self._state["updated_at"] = data["updated_at"]

    def _save_locked(self) -> None:
        self._state["updated_at"] = utc_now_iso(self._clock())
        if self.path is None:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(self.path.parent, 0o700)
        except OSError:
            pass
        payload = json.dumps(self._state, indent=2, sort_keys=True) + "\n"
        fd, tmp_name = tempfile.mkstemp(prefix=".state-", suffix=".tmp", dir=str(self.path.parent))
        try:
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                handle.write(payload)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(tmp_name, self.path)
        except BaseException:
            try:
                os.unlink(tmp_name)
            except OSError:
                pass
            raise

    def _reserved_locked(self, category: str | None = None) -> float:
        total = 0.0
        for item in self._state["reservations"].values():
            if category is None or item.get("category") == category:
                total += float(item.get("amount_usd", 0.0))
        return round(total, 6)

    def _limit_for(self, category: str) -> float:
        return self.live_limit_usd if category == "live" else self.decision_limit_usd

    def remaining(self, category: str) -> float:
        with self._lock:
            cat_spent = float(self._state["spent_usd"][category])
            cat_reserved = self._reserved_locked(category)
            cat_remaining = self._limit_for(category) - (cat_spent + cat_reserved)
            total_spent = float(self._state["spent_usd"]["live"]) + float(self._state["spent_usd"]["decision"])
            total_reserved = self._reserved_locked(None)
            total_remaining = self.total_limit_usd - (total_spent + total_reserved)
            return round(max(0.0, min(cat_remaining, total_remaining)), 6)

    def reserve(self, category: str, provider: str, amount_usd: float) -> Reservation:
        if category not in ("live", "decision"):
            raise ValueError(f"unknown spend category: {category}")
        amount = round(max(0.0, float(amount_usd)), 6)
        with self._lock:
            cat_spent = float(self._state["spent_usd"][category])
            cat_reserved = self._reserved_locked(category)
            cat_limit = self._limit_for(category)
            total_spent = float(self._state["spent_usd"]["live"]) + float(self._state["spent_usd"]["decision"])
            total_reserved = self._reserved_locked(None)

            cat_remaining = cat_limit - (cat_spent + cat_reserved)
            total_remaining = self.total_limit_usd - (total_spent + total_reserved)
            if amount > 0 and (cat_spent + cat_reserved + amount > cat_limit + 1e-9):
                raise SpendLimitExceeded(category, cat_remaining, amount)
            if amount > 0 and (total_spent + total_reserved + amount > self.total_limit_usd + 1e-9):
                raise SpendLimitExceeded("total", total_remaining, amount)

            res_id = uuid.uuid4().hex
            self._state["reservations"][res_id] = {
                "category": category,
                "provider": provider,
                "amount_usd": amount,
                "created_at": utc_now_iso(self._clock()),
            }
            self._save_locked()
            return Reservation(id=res_id, category=category, provider=provider, amount_usd=amount)

    def settle(self, reservation: Reservation, actual_usd: float, *, count_call: bool = True) -> float:
        charged = round(max(0.0, float(actual_usd)), 6)
        with self._lock:
            entry = self._state["reservations"].pop(reservation.id, None)
            if entry is None:
                return 0.0
            self._state["spent_usd"][reservation.category] = round(
                float(self._state["spent_usd"][reservation.category]) + charged, 6
            )
            if count_call:
                self._state["call_counts"][reservation.category] = (
                    int(self._state["call_counts"].get(reservation.category, 0)) + 1
                )
            self._save_locked()
            return charged

    def record_provider_result(
        self,
        provider: str,
        *,
        state: str,
        reason: str,
        latency_ms: int | None = None,
        at: float | None = None,
    ) -> None:
        if state not in PROVIDER_STATES:
            raise ValueError(f"invalid provider state: {state}")
        with self._lock:
            self._state["providers"][provider] = {
                "state": state,
                "reason": reason[:120],
                "last_real_call_at": utc_now_iso(self._clock() if at is None else at),
                "last_latency_ms": latency_ms,
            }
            self._save_locked()

    def get_provider_record(self, provider: str) -> dict[str, Any] | None:
        with self._lock:
            record = self._state["providers"].get(provider)
            return dict(record) if isinstance(record, dict) else None

    def spend_snapshot(self, *, active_sessions: int = 0) -> dict[str, Any]:
        with self._lock:
            live_spent = round(float(self._state["spent_usd"]["live"]), 6)
            live_res = self._reserved_locked("live")
            dec_spent = round(float(self._state["spent_usd"]["decision"]), 6)
            dec_res = self._reserved_locked("decision")
            total_spent = round(live_spent + dec_spent, 6)
            total_res = round(live_res + dec_res, 6)
            return {
                "live": {
                    "spent_usd": live_spent,
                    "reserved_usd": live_res,
                    "limit_usd": round(self.live_limit_usd, 6),
                    "remaining_usd": round(max(0.0, self.live_limit_usd - live_spent - live_res), 6),
                    "calls": int(self._state["call_counts"].get("live", 0)),
                },
                "decision": {
                    "spent_usd": dec_spent,
                    "reserved_usd": dec_res,
                    "limit_usd": round(self.decision_limit_usd, 6),
                    "remaining_usd": round(max(0.0, self.decision_limit_usd - dec_spent - dec_res), 6),
                    "calls": int(self._state["call_counts"].get("decision", 0)),
                },
                "total": {
                    "spent_usd": total_spent,
                    "reserved_usd": total_res,
                    "limit_usd": round(self.total_limit_usd, 6),
                    "remaining_usd": round(max(0.0, self.total_limit_usd - total_spent - total_res), 6),
                },
                "active_live_sessions": active_sessions,
                "updated_at": self._state["updated_at"],
            }
