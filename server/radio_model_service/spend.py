"""Persistent spending ledger, open session tracker, and provider state store.

Survives restarts via atomic JSON writes (temp file + fsync + os.replace, mode 0600)
coordinated with a cross-process flock lock file. Refuses to start on a corrupt file.
When exact cost is unknown, estimates high so limits fail closed.
"""

from __future__ import annotations

import contextlib
import fcntl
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
from typing import Any, Callable, Iterator

DEFAULT_LIVE_LIMIT_USD = 10.0
DEFAULT_DECISION_LIMIT_USD = 1.0
DEFAULT_TOTAL_LIMIT_USD = 11.0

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


class CorruptStateError(RuntimeError):
    """Raised when the persisted state file is unreadable or invalid."""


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
    session_id: str | None = None
    deadline_at: float | None = None
    started_at: float | None = None
    pid: int | None = None


def _ensure_parent_dir(parent: Path) -> None:
    """Create parent directory if missing and apply 0700 only to a directory we create."""
    if parent.exists():
        return
    parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(parent, 0o700)
    except OSError:
        pass


def _pid_is_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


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


def reserve_live_amount(max_seconds: float, *, rate_per_min: float = LIVE_ESTIMATE_USD_PER_MIN) -> float:
    minutes = max(1, math.ceil(max_seconds / 60.0))
    return round(minutes * rate_per_min, 6)


def _validate_non_negative_number(value: Any, label: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise CorruptStateError(f"corrupt state file: invalid {label}")
    f = float(value)
    if not math.isfinite(f) or f < 0:
        raise CorruptStateError(f"corrupt state file: negative or non-finite {label}")
    return f


class StateStore:
    """Persists running spend totals, open reservations/sessions, and provider outcomes."""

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
        self._lock_path = self.path.with_name(f"{self.path.name}.lock") if self.path else None
        self.live_limit_usd = float(live_limit_usd)
        self.decision_limit_usd = float(decision_limit_usd)
        self.total_limit_usd = float(total_limit_usd)
        self._clock = clock
        self._lock = threading.Lock()
        self._state: dict[str, Any] = self._empty_state()
        if self.path is not None:
            with self._file_lock(exclusive=False):
                self._load_locked()

    def _empty_state(self) -> dict[str, Any]:
        return {
            "version": 1,
            "spent_usd": {"live": 0.0, "decision": 0.0},
            "reservations": {},
            "providers": {},
            "call_counts": {"live": 0, "decision": 0},
            "updated_at": utc_now_iso(self._clock()),
        }

    @contextlib.contextmanager
    def _file_lock(self, *, exclusive: bool) -> Iterator[None]:
        if self._lock_path is None:
            yield
            return
        _ensure_parent_dir(self._lock_path.parent)
        fd = os.open(str(self._lock_path), os.O_CREAT | os.O_RDWR, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX if exclusive else fcntl.LOCK_SH)
            try:
                yield
            finally:
                fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)

    def _load_locked(self) -> None:
        if self.path is None or not self.path.exists():
            self._state = self._empty_state()
            return
        try:
            raw = self.path.read_text(encoding="utf-8")
            data = json.loads(raw)
        except (OSError, UnicodeDecodeError, ValueError) as exc:
            raise CorruptStateError(
                f"corrupt state file at {self.path}: inspect or move it before starting ({type(exc).__name__})"
            ) from exc
        if not isinstance(data, dict):
            raise CorruptStateError(f"corrupt state file at {self.path}: root must be a JSON object")

        spent = data.get("spent_usd")
        if not isinstance(spent, dict):
            raise CorruptStateError(f"corrupt state file at {self.path}: missing spent_usd object")
        live_spent = _validate_non_negative_number(spent.get("live"), "spent_usd.live")
        dec_spent = _validate_non_negative_number(spent.get("decision"), "spent_usd.decision")

        reservations_raw = data.get("reservations", {})
        if not isinstance(reservations_raw, dict):
            raise CorruptStateError(f"corrupt state file at {self.path}: reservations must be an object")
        reservations: dict[str, dict[str, Any]] = {}
        for k, v in reservations_raw.items():
            if not isinstance(v, dict):
                raise CorruptStateError(f"corrupt state file at {self.path}: invalid reservation entry")
            cat = v.get("category")
            if cat not in ("live", "decision"):
                raise CorruptStateError(f"corrupt state file at {self.path}: invalid reservation category")
            amount = _validate_non_negative_number(v.get("amount_usd"), "reservation.amount_usd")
            session_id = v.get("session_id")
            if session_id is not None and not isinstance(session_id, str):
                raise CorruptStateError(f"corrupt state file at {self.path}: invalid session_id")
            deadline_at = v.get("deadline_at")
            if deadline_at is not None:
                deadline_at = _validate_non_negative_number(deadline_at, "reservation.deadline_at")
            started_at = v.get("started_at")
            if started_at is not None:
                started_at = _validate_non_negative_number(started_at, "reservation.started_at")
            pid = v.get("pid")
            if pid is not None and (type(pid) is not int or pid <= 0):
                raise CorruptStateError(f"corrupt state file at {self.path}: invalid reservation pid")
            reservations[str(k)] = {
                "category": cat,
                "provider": str(v.get("provider", "")),
                "amount_usd": amount,
                "created_at": str(v.get("created_at", "")),
                "session_id": session_id,
                "deadline_at": deadline_at,
                "started_at": started_at,
                "pid": pid,
            }

        providers_raw = data.get("providers", {})
        if not isinstance(providers_raw, dict):
            raise CorruptStateError(f"corrupt state file at {self.path}: providers must be an object")
        providers = {str(k): dict(v) for k, v in providers_raw.items() if isinstance(v, dict)}

        counts_raw = data.get("call_counts", {})
        if not isinstance(counts_raw, dict):
            raise CorruptStateError(f"corrupt state file at {self.path}: call_counts must be an object")
        live_calls = counts_raw.get("live", 0)
        dec_calls = counts_raw.get("decision", 0)
        if type(live_calls) is not int or live_calls < 0 or type(dec_calls) is not int or dec_calls < 0:
            raise CorruptStateError(f"corrupt state file at {self.path}: invalid call_counts")

        updated_at = data.get("updated_at")
        self._state = {
            "version": 1,
            "spent_usd": {"live": live_spent, "decision": dec_spent},
            "reservations": reservations,
            "providers": providers,
            "call_counts": {"live": live_calls, "decision": dec_calls},
            "updated_at": updated_at if isinstance(updated_at, str) else utc_now_iso(self._clock()),
        }

    def _save_locked(self) -> None:
        self._state["updated_at"] = utc_now_iso(self._clock())
        if self.path is None:
            return
        _ensure_parent_dir(self.path.parent)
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
            with self._file_lock(exclusive=False):
                if self.path is not None:
                    self._load_locked()
                cat_spent = float(self._state["spent_usd"][category])
                cat_reserved = self._reserved_locked(category)
                cat_remaining = self._limit_for(category) - (cat_spent + cat_reserved)
                total_spent = float(self._state["spent_usd"]["live"]) + float(self._state["spent_usd"]["decision"])
                total_reserved = self._reserved_locked(None)
                total_remaining = self.total_limit_usd - (total_spent + total_reserved)
                return round(max(0.0, min(cat_remaining, total_remaining)), 6)

    def reserve(
        self,
        category: str,
        provider: str,
        amount_usd: float,
        *,
        session_id: str | None = None,
        deadline_at: float | None = None,
        started_at: float | None = None,
    ) -> Reservation:
        if category not in ("live", "decision"):
            raise ValueError(f"unknown spend category: {category}")
        amount = round(max(0.0, float(amount_usd)), 6)
        with self._lock:
            with self._file_lock(exclusive=True):
                if self.path is not None:
                    self._load_locked()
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
                owner_pid = os.getpid()
                self._state["reservations"][res_id] = {
                    "category": category,
                    "provider": provider,
                    "amount_usd": amount,
                    "created_at": utc_now_iso(self._clock()),
                    "session_id": session_id,
                    "deadline_at": deadline_at,
                    "started_at": started_at,
                    "pid": owner_pid,
                }
                self._save_locked()
                return Reservation(
                    id=res_id,
                    category=category,
                    provider=provider,
                    amount_usd=amount,
                    session_id=session_id,
                    deadline_at=deadline_at,
                    started_at=started_at,
                    pid=owner_pid,
                )

    def attach_session(
        self,
        reservation: Reservation,
        *,
        session_id: str,
        started_at: float,
        deadline_at: float,
    ) -> Reservation:
        """Persist an open live session's id and deadline on its existing reservation."""
        with self._lock:
            with self._file_lock(exclusive=True):
                if self.path is not None:
                    self._load_locked()
                entry = self._state["reservations"].get(reservation.id)
                if entry is not None:
                    entry["session_id"] = session_id
                    entry["started_at"] = started_at
                    entry["deadline_at"] = deadline_at
                    self._save_locked()
        return Reservation(
            id=reservation.id,
            category=reservation.category,
            provider=reservation.provider,
            amount_usd=reservation.amount_usd,
            session_id=session_id,
            deadline_at=deadline_at,
            started_at=started_at,
        )

    def open_session_reservations(self) -> list[Reservation]:
        with self._lock:
            with self._file_lock(exclusive=False):
                if self.path is not None:
                    self._load_locked()
                out: list[Reservation] = []
                for res_id, entry in self._state["reservations"].items():
                    sid = entry.get("session_id")
                    if isinstance(sid, str) and sid:
                        out.append(
                            Reservation(
                                id=res_id,
                                category=str(entry["category"]),
                                provider=str(entry.get("provider", "")),
                                amount_usd=float(entry["amount_usd"]),
                                session_id=sid,
                                deadline_at=entry.get("deadline_at"),
                                started_at=entry.get("started_at"),
                                pid=entry.get("pid"),
                            )
                        )
                return out

    def orphaned_reservations_without_session(self) -> list[Reservation]:
        """Reservations with no session_id whose owning process is dead or unknown."""
        my_pid = os.getpid()
        with self._lock:
            with self._file_lock(exclusive=False):
                if self.path is not None:
                    self._load_locked()
                out: list[Reservation] = []
                for res_id, entry in self._state["reservations"].items():
                    if entry.get("session_id"):
                        continue
                    owner_pid = entry.get("pid")
                    # Keep reservations held by another live process (e.g., an active probe).
                    if isinstance(owner_pid, int) and owner_pid != my_pid and _pid_is_alive(owner_pid):
                        continue
                    out.append(
                        Reservation(
                            id=res_id,
                            category=str(entry["category"]),
                            provider=str(entry.get("provider", "")),
                            amount_usd=float(entry["amount_usd"]),
                            session_id=None,
                            deadline_at=entry.get("deadline_at"),
                            started_at=entry.get("started_at"),
                            pid=owner_pid,
                        )
                    )
                return out

    def settle(self, reservation: Reservation, actual_usd: float, *, count_call: bool = True) -> float:
        charged = round(max(0.0, float(actual_usd)), 6)
        with self._lock:
            with self._file_lock(exclusive=True):
                if self.path is not None:
                    self._load_locked()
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
            with self._file_lock(exclusive=True):
                if self.path is not None:
                    self._load_locked()
                self._state["providers"][provider] = {
                    "state": state,
                    "reason": reason[:120],
                    "last_real_call_at": utc_now_iso(self._clock() if at is None else at),
                    "last_real_call_ts": round(self._clock() if at is None else at, 3),
                    "last_latency_ms": latency_ms,
                }
                self._save_locked()

    def get_provider_record(self, provider: str) -> dict[str, Any] | None:
        with self._lock:
            with self._file_lock(exclusive=False):
                if self.path is not None:
                    self._load_locked()
                record = self._state["providers"].get(provider)
                return dict(record) if isinstance(record, dict) else None

    def spend_snapshot(self, *, active_sessions: int = 0) -> dict[str, Any]:
        with self._lock:
            with self._file_lock(exclusive=False):
                if self.path is not None:
                    self._load_locked()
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
