"""Core orchestration for Radio's model service.

Tracks honest provider states (ready, no_key, no_credit, failing, not_checked) with the
timestamp of the last real call; enforces persistent spending limits; handles GPT-Live
session lifecycle including sideband close retries, startup recovery, and auto-hangup.
"""

from __future__ import annotations

import json
import logging
import math
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable, Mapping, Sequence

from .providers import (
    DEFAULT_DECISION_TIMEOUT_S,
    DEFAULT_LIVE_TIMEOUT_S,
    DecisionAdapter,
    GeminiDecisionsProvider,
    JevDecisionsProvider,
    OpenAIDecisionsProvider,
    OpenAIGptLiveProvider,
    OpenAIRealtimeProvider,
    ProviderError,
)
from .secrets import SecretSpec, SecretStore, default_provider_specs
from .spend import (
    LIVE_ESTIMATE_USD_PER_MIN,
    LIVE_MIN_SESSION_CHARGE_USD,
    REALTIME_SECRET_ESTIMATE_USD,
    Reservation,
    SpendLimitExceeded,
    StateStore,
    estimate_decision_cost,
    estimate_live_cost,
    reserve_live_amount,
    utc_now_iso,
)
from .types import ImageInput, Question, ValidationError

logger = logging.getLogger("radio_model_service.service")

DEFAULT_DECISION_CHAIN = ("gemini-paid", "jev", "openai-decisions", "typesafe-direct", "gemini-free")
DEFAULT_DECISION_DEADLINE_S = 5.0
DEFAULT_NO_CREDIT_COOLDOWN_S = 300.0
DEFAULT_MAX_LIVE_SESSION_S = 600
REALTIME_FIXED_TTL_S = 60
MIN_PROVIDER_SLICE_S = 0.1
DEFAULT_HANGUP_RETRIES = 3
DEFAULT_HANGUP_RETRY_DELAY_S = 0.5


class NoProviderAvailable(RuntimeError):
    """No provider answered the decision request."""

    def __init__(self, message: str, attempts: list[dict[str, Any]], *, status: int = 503) -> None:
        super().__init__(message)
        self.attempts = attempts
        self.status = status


@dataclass
class _ActiveLiveSession:
    session_id: str
    started_at: float
    expires_at: float
    max_seconds: int
    model: str
    reservation: Reservation
    timer: threading.Timer | None = None
    closing: bool = False
    ended: bool = False
    settled: bool = False


class ModelService:
    """Thread-safe facade over decision providers, GPT-Live, and Realtime."""

    def __init__(
        self,
        *,
        secrets: SecretStore,
        state: StateStore,
        decision_providers: Mapping[str, DecisionAdapter] | None = None,
        secret_specs: Mapping[str, SecretSpec] | None = None,
        decision_chain: Sequence[str] = DEFAULT_DECISION_CHAIN,
        allow_training: bool = True,
        decision_timeout_s: float = DEFAULT_DECISION_TIMEOUT_S,
        decision_deadline_s: float = DEFAULT_DECISION_DEADLINE_S,
        no_credit_cooldown_s: float = DEFAULT_NO_CREDIT_COOLDOWN_S,
        live_provider: OpenAIGptLiveProvider | None = None,
        realtime_provider: OpenAIRealtimeProvider | None = None,
        live_rate_usd_per_min: float = LIVE_ESTIMATE_USD_PER_MIN,
        realtime_estimate_usd: float = REALTIME_SECRET_ESTIMATE_USD,
        max_live_session_s: int = DEFAULT_MAX_LIVE_SESSION_S,
        hangup_retries: int = DEFAULT_HANGUP_RETRIES,
        hangup_retry_delay_s: float = DEFAULT_HANGUP_RETRY_DELAY_S,
        clock: Callable[[], float] = time.time,
        monotonic: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self.secrets = secrets
        self.state = state
        self.secret_specs = dict(secret_specs or default_provider_specs())
        self.decision_providers: dict[str, DecisionAdapter] = (
            dict(decision_providers)
            if decision_providers is not None
            else {
                "gemini-paid": GeminiDecisionsProvider("gemini-paid", trains_on_input=False),
                "jev": JevDecisionsProvider("jev", openrouter=True, trains_on_input=False),
                "openai-decisions": OpenAIDecisionsProvider("openai-decisions", trains_on_input=False),
                "typesafe-direct": JevDecisionsProvider(
                    "typesafe-direct",
                    base_url="https://api.typesafe.ai/v1",
                    model="jev-latest",
                    openrouter=False,
                    trains_on_input=False,
                ),
                "gemini-free": GeminiDecisionsProvider("gemini-free", trains_on_input=True),
            }
        )
        self.decision_chain = tuple(decision_chain)
        # Free tier is ON by default as the last fallback, strictly for words_only requests.
        self.allow_training = bool(allow_training)
        self.decision_timeout_s = float(decision_timeout_s)
        self.decision_deadline_s = float(decision_deadline_s)
        self.no_credit_cooldown_s = float(no_credit_cooldown_s)
        self.live_provider = live_provider or OpenAIGptLiveProvider()
        self.realtime_provider = realtime_provider or OpenAIRealtimeProvider()
        self.live_rate_usd_per_min = float(live_rate_usd_per_min)
        self.realtime_estimate_usd = float(realtime_estimate_usd)
        self.max_live_session_s = int(max_live_session_s)
        self.hangup_retries = max(1, int(hangup_retries))
        self.hangup_retry_delay_s = max(0.0, float(hangup_retry_delay_s))
        self._clock = clock
        self._monotonic = monotonic
        self._sleep = sleep
        self._sessions_lock = threading.Lock()
        self._sessions: dict[str, _ActiveLiveSession] = {}

    def _spec_for(self, provider_name: str) -> SecretSpec:
        if provider_name in ("openai-decisions", "openai-live", "openai-realtime"):
            return self.secret_specs.get("openai", SecretSpec())
        return self.secret_specs.get(provider_name, SecretSpec())

    def _record_outcome(self, provider_name: str, err: ProviderError | None, latency_ms: int) -> None:
        if err is None:
            self.state.record_provider_result(
                provider_name,
                state="ready",
                reason="ok",
                latency_ms=latency_ms,
                at=self._clock(),
            )
            return
        if err.code == "no_credit":
            state = "no_credit"
        elif err.code == "no_key":
            state = "no_key"
        else:
            state = "failing"
        self.state.record_provider_result(
            provider_name,
            state=state,
            reason=err.reason,
            latency_ms=latency_ms,
            at=self._clock(),
        )

    def _in_no_credit_cooldown(self, provider_name: str) -> bool:
        if self.no_credit_cooldown_s <= 0:
            return False
        record = self.state.get_provider_record(provider_name)
        if not record or record.get("state") != "no_credit":
            return False
        ts = record.get("last_real_call_ts")
        if not isinstance(ts, (int, float)):
            return False
        return (self._clock() - float(ts)) < self.no_credit_cooldown_s

    def _provider_status(self, name: str, kind: str, model: str, *, trains_on_input: bool = False) -> dict[str, Any]:
        spec = self._spec_for(name)
        has_key = self.secrets.has_key(spec)
        enabled = not (trains_on_input and not self.allow_training)
        record = self.state.get_provider_record(name)
        if not has_key:
            state = "no_key"
            reason = "no key configured"
            last_call = record.get("last_real_call_at") if record else None
            last_ms = record.get("last_latency_ms") if record else None
        elif record is None or record.get("state") in (None, "no_key", "not_checked"):
            state = "not_checked"
            if trains_on_input and enabled:
                reason = "not yet checked; words_only fallback only"
            elif trains_on_input:
                reason = "training provider disabled"
            else:
                reason = "not yet checked with a real call"
            last_call = record.get("last_real_call_at") if record else None
            last_ms = record.get("last_latency_ms") if record else None
        else:
            state = str(record["state"])
            reason = str(record.get("reason") or "")
            if trains_on_input and enabled:
                reason = f"{reason}; words_only fallback only" if reason else "words_only fallback only"
            elif trains_on_input:
                reason = f"{reason}; training provider disabled" if reason else "training provider disabled"
            last_call = record.get("last_real_call_at")
            last_ms = record.get("last_latency_ms")
        return {
            "name": name,
            "kind": kind,
            "model": model,
            "state": state,
            "reason": reason,
            "trains_on_input": trains_on_input,
            "enabled": enabled,
            "last_real_call_at": last_call,
            "last_latency_ms": last_ms,
        }

    def status_snapshot(self) -> dict[str, Any]:
        providers: dict[str, Any] = {}
        for name, adapter in self.decision_providers.items():
            providers[name] = self._provider_status(
                name,
                "decision",
                adapter.model,
                trains_on_input=adapter.trains_on_input,
            )
        providers["openai-live"] = self._provider_status(
            "openai-live",
            "live",
            self.live_provider.model,
        )
        providers["openai-realtime"] = self._provider_status(
            "openai-realtime",
            "live",
            self.realtime_provider.model,
        )
        return {
            "providers": providers,
            "default_decision_chain": list(self.decision_chain),
            "allow_training": self.allow_training,
            "decision_timeout_s": self.decision_timeout_s,
            "decision_deadline_s": self.decision_deadline_s,
            "no_credit_cooldown_s": self.no_credit_cooldown_s,
        }

    def spend_snapshot(self) -> dict[str, Any]:
        with self._sessions_lock:
            active = sum(1 for s in self._sessions.values() if not s.ended)
        return self.state.spend_snapshot(active_sessions=active)

    def _approx_decision_bytes(
        self,
        questions: Sequence[Question],
        text: str,
        state: Mapping[str, Any] | None,
        images: Sequence[ImageInput],
    ) -> int:
        total = len(text.encode("utf-8"))
        if state is not None:
            total += len(json.dumps(state).encode("utf-8"))
        for img in images:
            total += len(img.data)
        for q in questions:
            total += len(q.name.encode("utf-8")) + len(q.instructions.encode("utf-8"))
            if q.options:
                total += sum(len(opt.encode("utf-8")) for opt in q.options)
        return total + 64

    def _free_tier_eligible(
        self,
        *,
        words_only: bool,
        images: Sequence[ImageInput],
        state: Mapping[str, Any] | None,
        questions: Sequence[Question],
    ) -> tuple[bool, str]:
        if not words_only:
            return False, "requires words_only=true"
        if images:
            return False, "images cannot be sent to free tier"
        if state is not None and len(state) > 0:
            return False, "state cannot be sent to free tier"
        if any(q.screen_derived for q in questions):
            return False, "screen_derived question cannot be sent to free tier"
        return True, ""

    def decide(
        self,
        questions: Sequence[Question],
        *,
        text: str = "",
        images: Sequence[ImageInput] = (),
        state: Mapping[str, Any] | None = None,
        provider: str | None = None,
        words_only: bool = False,
        timeout_s: float | None = None,
        deadline_s: float | None = None,
    ) -> dict[str, Any]:
        if provider is not None:
            if provider not in self.decision_providers:
                raise ValidationError("unknown provider")
            candidates = [provider]
        else:
            candidates = [p for p in self.decision_chain if p in self.decision_providers]
        if not candidates:
            raise NoProviderAvailable("no decision providers configured", [])

        per_provider_timeout = self.decision_timeout_s if timeout_s is None else float(timeout_s)
        overall_deadline_s = self.decision_deadline_s if deadline_s is None else float(deadline_s)
        deadline = self._monotonic() + overall_deadline_s

        approx_bytes = self._approx_decision_bytes(questions, text, state, images)
        attempts: list[dict[str, Any]] = []
        last_no_credit = False

        for name in candidates:
            adapter = self.decision_providers[name]
            call_images = images
            call_state = state

            if adapter.trains_on_input:
                if not self.allow_training:
                    attempts.append({"provider": name, "outcome": "disabled", "reason": "training provider disabled"})
                    continue
                eligible, skip_reason = self._free_tier_eligible(
                    words_only=words_only,
                    images=images,
                    state=state,
                    questions=questions,
                )
                if not eligible:
                    attempts.append({"provider": name, "outcome": "skipped_screen_data", "reason": skip_reason})
                    continue
                # Defense in depth: never forward images or state to a free-tier adapter.
                call_images = ()
                call_state = None

            if provider is None and self._in_no_credit_cooldown(name):
                attempts.append({"provider": name, "outcome": "no_credit_cooldown", "reason": "recent no_credit"})
                last_no_credit = True
                continue

            spec = self._spec_for(name)
            key = self.secrets.get_cached(spec)
            if not key:
                attempts.append({"provider": name, "outcome": "no_key", "reason": "no key configured"})
                continue

            remaining_budget = deadline - self._monotonic()
            if remaining_budget < MIN_PROVIDER_SLICE_S:
                attempts.append({"provider": name, "outcome": "no_time", "reason": "overall deadline reached"})
                continue
            slice_timeout = min(per_provider_timeout, remaining_budget)

            reserved_est = estimate_decision_cost(name, approx_bytes, input_tokens=None)
            try:
                reservation = self.state.reserve("decision", name, reserved_est)
            except SpendLimitExceeded as exc:
                if provider is not None:
                    raise
                attempts.append({
                    "provider": name,
                    "outcome": "spend_limit_reached",
                    "reason": f"{exc.category} spending limit reached",
                })
                continue
            started = self._monotonic()
            try:
                result = adapter.decide(
                    key,
                    questions,
                    text=text,
                    images=call_images,
                    state=call_state,
                    timeout_s=slice_timeout,
                )
            except ProviderError as exc:
                ms = round((self._monotonic() - started) * 1000)
                if exc.code == "bad_key":
                    self.secrets.refresh_in_background(spec.bws_project)
                # Release ONLY on a definite refusal (4xx excluding 408, or no_credit).
                if exc.definite_refusal:
                    self.state.settle(reservation, 0.0, count_call=False)
                else:
                    self.state.settle(reservation, reserved_est, count_call=True)
                self._record_outcome(name, exc, ms)
                logger.warning("decision provider=%s outcome=%s ms=%d", name, exc.code, ms)
                attempts.append({"provider": name, "outcome": exc.code, "reason": exc.reason, "ms": ms})
                last_no_credit = exc.code == "no_credit"
                continue
            except Exception as exc:  # pragma: no cover - defensive
                ms = round((self._monotonic() - started) * 1000)
                # Unknown failure after leaving the process: keep conservative reservation.
                self.state.settle(reservation, reserved_est, count_call=True)
                err = ProviderError("error", type(exc).__name__)
                self._record_outcome(name, err, ms)
                logger.warning("decision provider=%s outcome=error err=%s ms=%d", name, type(exc).__name__, ms)
                attempts.append({"provider": name, "outcome": "error", "reason": err.reason, "ms": ms})
                last_no_credit = False
                continue

            ms = round((self._monotonic() - started) * 1000)
            cost = estimate_decision_cost(name, result.payload_bytes or approx_bytes, input_tokens=result.input_tokens)
            charged = self.state.settle(reservation, cost, count_call=True)
            self._record_outcome(name, None, ms)
            logger.info("decision provider=%s outcome=ok ms=%d est_usd=%.6f", name, ms, charged)
            attempts.append({"provider": name, "outcome": "ok", "ms": ms})
            return {
                "provider": name,
                "model": result.model,
                "ms": ms,
                "answers": [a.to_dict() for a in result.answers],
                "estimated_cost_usd": charged,
                "attempts": attempts,
            }

        status = 402 if (len(candidates) == 1 and last_no_credit) else 503
        raise NoProviderAvailable("no decision provider succeeded", attempts, status=status)

    def _try_hangup(self, key: str | None, session_id: str) -> str:
        if not key:
            return "unconfirmed"
        for attempt in range(self.hangup_retries):
            outcome = self.live_provider.hangup_session(key, session_id)
            if outcome == "confirmed":
                return "confirmed"
            if attempt + 1 < self.hangup_retries and self.hangup_retry_delay_s > 0:
                self._sleep(self.hangup_retry_delay_s)
        return "unconfirmed"

    def recover_open_sessions(self) -> list[dict[str, Any]]:
        """Hang up open live sessions and settle orphaned reservations left by a dead process."""
        recovered: list[dict[str, Any]] = []
        key = self.secrets.get_cached(self._spec_for("openai-live"))
        for reservation in self.state.open_session_reservations():
            sid = reservation.session_id
            if not sid:
                continue
            with self._sessions_lock:
                if sid in self._sessions:
                    continue
            outcome = self._try_hangup(key, sid)
            if outcome == "confirmed":
                started = reservation.started_at if reservation.started_at is not None else self._clock()
                duration_s = max(0.0, self._clock() - started)
                charge = estimate_live_cost(duration_s, rate_per_min=self.live_rate_usd_per_min)
                charged = self.state.settle(reservation, charge, count_call=True)
            else:
                charged = self.state.settle(reservation, reservation.amount_usd, count_call=True)
            logger.warning("live_session startup recovery outcome=%s charged_usd=%.6f", outcome, charged)
            recovered.append({"session_id": sid, "upstream_outcome": outcome, "charged_usd": charged})

        for orphan in self.state.orphaned_reservations_without_session():
            charged = self.state.settle(orphan, orphan.amount_usd, count_call=True)
            logger.warning(
                "reservation startup recovery category=%s provider=%s charged_usd=%.6f",
                orphan.category,
                orphan.provider,
                charged,
            )
            recovered.append({
                "session_id": None,
                "reservation_id": orphan.id,
                "upstream_outcome": "orphan_settled",
                "charged_usd": charged,
            })
        return recovered

    def create_live_session(
        self,
        sdp_offer: str,
        *,
        model: str | None = None,
        voice: str | None = None,
        instructions: str = "",
        history: list[Any] | None = None,
        max_seconds: int | None = None,
        timeout_s: float = DEFAULT_LIVE_TIMEOUT_S,
        _timer_seconds_override: float | None = None,
    ) -> dict[str, Any]:
        if not isinstance(sdp_offer, str) or not sdp_offer.strip().startswith("v=0"):
            raise ValidationError("sdp must be a valid WebRTC SDP offer starting with v=0")

        spec = self._spec_for("openai-live")
        key = self.secrets.get_cached(spec)
        if not key:
            raise NoProviderAvailable("openai-live has no key configured", [], status=503)

        if max_seconds is not None:
            requested_s = int(max_seconds)
            if requested_s < 15 or requested_s > self.max_live_session_s:
                raise ValidationError(f"max_seconds must be between 15 and {self.max_live_session_s}")
        else:
            requested_s = self.max_live_session_s

        remaining = self.state.remaining("live")
        rate_per_s = self.live_rate_usd_per_min / 60.0
        max_affordable_s = int(math.floor(remaining / rate_per_s)) if rate_per_s > 0 else self.max_live_session_s
        if max_affordable_s < 15 or remaining + 1e-9 < LIVE_MIN_SESSION_CHARGE_USD:
            required = max(LIVE_MIN_SESSION_CHARGE_USD, reserve_live_amount(60, rate_per_min=self.live_rate_usd_per_min))
            raise SpendLimitExceeded("live", remaining, required)

        effective_s = min(requested_s, self.max_live_session_s, max_affordable_s)
        reserve_usd = min(remaining, reserve_live_amount(effective_s, rate_per_min=self.live_rate_usd_per_min))
        if reserve_usd <= 0:
            raise SpendLimitExceeded("live", remaining, reserve_live_amount(60, rate_per_min=self.live_rate_usd_per_min))

        reservation = self.state.reserve("live", "openai-live", reserve_usd)
        started_wall = self._clock()
        started_mono = self._monotonic()
        try:
            created = self.live_provider.create_webrtc_session(
                key,
                sdp_offer,
                model=model,
                voice=voice,
                instructions=instructions,
                history=history,
                timeout_s=timeout_s,
            )
        except ProviderError as exc:
            ms = round((self._monotonic() - started_mono) * 1000)
            if exc.code == "bad_key":
                self.secrets.get(spec, refresh=True)
            # If the unreadable reply still carried a session id, try to close it right away.
            if exc.session_id:
                self._try_hangup(key, exc.session_id)
            if exc.definite_refusal:
                self.state.settle(reservation, 0.0, count_call=False)
            else:
                self.state.settle(reservation, reserve_usd, count_call=True)
            self._record_outcome("openai-live", exc, ms)
            logger.warning("live_session provider=openai-live outcome=%s ms=%d", exc.code, ms)
            status = 402 if exc.code == "no_credit" else 503
            raise NoProviderAvailable(
                f"openai-live refused ({exc.code})",
                [{"provider": "openai-live", "outcome": exc.code, "reason": exc.reason, "ms": ms}],
                status=status,
            ) from None

        ms = round((self._monotonic() - started_mono) * 1000)
        expires_at = started_wall + effective_s
        reservation = self.state.attach_session(
            reservation,
            session_id=created.session_id,
            started_at=started_wall,
            deadline_at=expires_at,
        )
        self._record_outcome("openai-live", None, ms)

        delay = max(0.0, expires_at - self._clock()) if _timer_seconds_override is None else float(_timer_seconds_override)
        timer = threading.Timer(delay, self._auto_hangup, args=(created.session_id,))
        timer.daemon = True
        session = _ActiveLiveSession(
            session_id=created.session_id,
            started_at=started_wall,
            expires_at=expires_at,
            max_seconds=effective_s,
            model=created.model,
            reservation=reservation,
            timer=timer,
        )
        with self._sessions_lock:
            self._sessions[created.session_id] = session
        timer.start()
        logger.info(
            "live_session provider=openai-live outcome=ok ms=%d max_s=%d reserved_usd=%.4f",
            ms,
            effective_s,
            reserve_usd,
        )
        return {
            "session": {"id": created.session_id},
            "transport": {"type": "webrtc", "sdp": created.sdp_answer},
            "provider": "openai-live",
            "model": created.model,
            "max_seconds": effective_s,
            "expires_at": utc_now_iso(expires_at),
            "reserved_usd": reserve_usd,
            "spend": self.spend_snapshot(),
        }

    def _auto_hangup(self, session_id: str) -> None:
        logger.info("live_session auto-hangup triggered for spending/time limit")
        self.hangup_live_session(session_id, charge_full_on_unconfirmed=True)

    def hangup_live_session(
        self,
        session_id: str,
        *,
        charge_full_on_unconfirmed: bool = False,
    ) -> dict[str, Any]:
        # Build all replies and run network I/O outside _sessions_lock to prevent deadlocks.
        timer_to_cancel: threading.Timer | None = None
        reservation: Reservation | None = None
        started_at = 0.0
        state_label: str | None = None

        with self._sessions_lock:
            session = self._sessions.get(session_id)
            if session is None:
                state_label = "unknown"
            elif session.ended:
                state_label = "already_ended"
            elif session.settled:
                state_label = "unconfirmed"
            elif session.closing:
                state_label = "closing"
            else:
                session.closing = True
                timer_to_cancel = session.timer
                session.timer = None
                reservation = session.reservation
                started_at = session.started_at

        if state_label is not None:
            return {
                "session_id": session_id,
                "ended": state_label == "already_ended",
                "upstream_outcome": state_label,
                "duration_s": 0.0,
                "charged_usd": 0.0,
                "spend": self.spend_snapshot(),
            }

        assert reservation is not None
        if timer_to_cancel is not None:
            timer_to_cancel.cancel()

        key = self.secrets.get_cached(self._spec_for("openai-live"))
        outcome = self._try_hangup(key, session_id)
        duration_s = max(0.0, self._clock() - started_at)

        if outcome == "confirmed":
            est_charge = estimate_live_cost(duration_s, rate_per_min=self.live_rate_usd_per_min)
            charged = self.state.settle(reservation, est_charge, count_call=True)
            with self._sessions_lock:
                session = self._sessions.get(session_id)
                if session is not None:
                    session.ended = True
                    session.closing = False
            logger.info("live_session hangup outcome=confirmed duration_s=%.1f charged_usd=%.6f", duration_s, charged)
            return {
                "session_id": session_id,
                "ended": True,
                "upstream_outcome": "confirmed",
                "duration_s": round(duration_s, 2),
                "charged_usd": charged,
                "spend": self.spend_snapshot(),
            }

        # Unconfirmed hangup MUST NOT count as ended.
        if charge_full_on_unconfirmed:
            charged = self.state.settle(reservation, reservation.amount_usd, count_call=True)
            with self._sessions_lock:
                session = self._sessions.get(session_id)
                if session is not None:
                    session.closing = False
                    session.ended = False
                    session.settled = True
            logger.warning("live_session hangup outcome=unconfirmed charged_full_usd=%.6f", charged)
            return {
                "session_id": session_id,
                "ended": False,
                "upstream_outcome": "unconfirmed",
                "duration_s": round(duration_s, 2),
                "charged_usd": charged,
                "spend": self.spend_snapshot(),
            }

        # Manual hangup failed: keep the session and its reserved money open so retries or deadline settle it.
        with self._sessions_lock:
            session = self._sessions.get(session_id)
            if session is not None:
                session.closing = False
                session.ended = False
                # The deadline timer was cancelled above (or fired while closing), so set it again.
                delay = max(0.0, session.expires_at - self._clock())
                session.timer = threading.Timer(delay, self._auto_hangup, args=(session_id,))
                session.timer.daemon = True
                session.timer.start()
        logger.warning("live_session hangup outcome=unconfirmed reservation_kept_usd=%.6f", reservation.amount_usd)
        return {
            "session_id": session_id,
            "ended": False,
            "upstream_outcome": "unconfirmed",
            "duration_s": round(duration_s, 2),
            "charged_usd": 0.0,
            "spend": self.spend_snapshot(),
        }

    def create_realtime_secret(
        self,
        *,
        model: str | None = None,
        voice: str | None = None,
        instructions: str = "",
        ttl_seconds: int = REALTIME_FIXED_TTL_S,
        tools: list[dict[str, Any]] | None = None,
        tool_choice: str = "auto",
        timeout_s: float = DEFAULT_LIVE_TIMEOUT_S,
    ) -> dict[str, Any]:
        # Fixed 60 s TTL and configured model only.
        if type(ttl_seconds) is not int or ttl_seconds != REALTIME_FIXED_TTL_S:
            raise ValidationError(f"ttl_seconds is fixed at {REALTIME_FIXED_TTL_S}")
        if model is not None and model.strip() != self.realtime_provider.model:
            raise ValidationError(f"only configured model {self.realtime_provider.model!r} is allowed")

        spec = self._spec_for("openai-realtime")
        key = self.secrets.get_cached(spec)
        if not key:
            raise NoProviderAvailable("openai-realtime has no key configured", [], status=503)

        reservation = self.state.reserve("live", "openai-realtime", self.realtime_estimate_usd)
        started_mono = self._monotonic()
        try:
            secret = self.realtime_provider.create_client_secret(
                key,
                model=self.realtime_provider.model,
                voice=voice,
                instructions=instructions,
                ttl_seconds=REALTIME_FIXED_TTL_S,
                tools=tools,
                tool_choice=tool_choice,
                timeout_s=timeout_s,
            )
        except ProviderError as exc:
            ms = round((self._monotonic() - started_mono) * 1000)
            if exc.code == "bad_key":
                self.secrets.get(spec, refresh=True)
            if exc.definite_refusal:
                self.state.settle(reservation, 0.0, count_call=False)
            else:
                self.state.settle(reservation, self.realtime_estimate_usd, count_call=True)
            self._record_outcome("openai-realtime", exc, ms)
            logger.warning("realtime_secret provider=openai-realtime outcome=%s ms=%d", exc.code, ms)
            status = 402 if exc.code == "no_credit" else 503
            raise NoProviderAvailable(
                f"openai-realtime refused ({exc.code})",
                [{"provider": "openai-realtime", "outcome": exc.code, "reason": exc.reason, "ms": ms}],
                status=status,
            ) from None

        ms = round((self._monotonic() - started_mono) * 1000)
        charged = self.state.settle(reservation, self.realtime_estimate_usd, count_call=True)
        self._record_outcome("openai-realtime", None, ms)
        logger.info("realtime_secret provider=openai-realtime outcome=ok ms=%d est_usd=%.4f", ms, charged)
        return {
            "provider": "openai-realtime",
            "credential": secret.value,
            "expires_at": utc_now_iso(float(secret.expires_at)),
            "model": secret.model,
            "url": secret.url,
            "ttl_seconds": REALTIME_FIXED_TTL_S,
            "reserved_usd": charged,
            "spend": self.spend_snapshot(),
        }

    def close(self) -> None:
        """Stop background key refresh, cancel timers, and attempt to close active GPT-Live sessions."""
        self.secrets.stop_background_refresh()
        with self._sessions_lock:
            active_ids = [sid for sid, s in self._sessions.items() if not s.ended and not s.settled]
        for sid in active_ids:
            try:
                self.hangup_live_session(sid, charge_full_on_unconfirmed=True)
            except Exception as exc:  # pragma: no cover - defensive
                logger.warning("shutdown hangup failed err=%s", type(exc).__name__)
