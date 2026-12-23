"""Core orchestration for Radio's model service.

Tracks honest provider states (ready, no_key, no_credit, failing, not_checked) with the
timestamp of the last real call; enforces persistent spending limits; handles GPT-Live
session lifecycle including automatic hangup at the spending limit.
"""

from __future__ import annotations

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

DEFAULT_DECISION_CHAIN = ("gemini-paid", "jev", "openai-decisions", "typesafe-direct")
DEFAULT_MAX_LIVE_SESSION_S = 600
MIN_LIVE_TTL_S = 60
MAX_LIVE_TTL_S = 3600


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
    ended: bool = False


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
        allow_training: bool = False,
        live_provider: OpenAIGptLiveProvider | None = None,
        realtime_provider: OpenAIRealtimeProvider | None = None,
        live_rate_usd_per_min: float = LIVE_ESTIMATE_USD_PER_MIN,
        realtime_estimate_usd: float = REALTIME_SECRET_ESTIMATE_USD,
        max_live_session_s: int = DEFAULT_MAX_LIVE_SESSION_S,
        clock: Callable[[], float] = time.time,
        monotonic: Callable[[], float] = time.monotonic,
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
        self.allow_training = bool(allow_training)
        self.live_provider = live_provider or OpenAIGptLiveProvider()
        self.realtime_provider = realtime_provider or OpenAIRealtimeProvider()
        self.live_rate_usd_per_min = float(live_rate_usd_per_min)
        self.realtime_estimate_usd = float(realtime_estimate_usd)
        self.max_live_session_s = int(max_live_session_s)
        self._clock = clock
        self._monotonic = monotonic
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
            # Having a key alone NEVER reports as ready.
            state = "not_checked"
            reason = "training provider disabled by default" if not enabled else "not yet checked with a real call"
            last_call = record.get("last_real_call_at") if record else None
            last_ms = record.get("last_latency_ms") if record else None
        else:
            state = str(record["state"])
            reason = str(record.get("reason") or "")
            if not enabled:
                reason = f"{reason}; training provider disabled by default" if reason else "training provider disabled by default"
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
        }

    def spend_snapshot(self) -> dict[str, Any]:
        with self._sessions_lock:
            active = sum(1 for s in self._sessions.values() if not s.ended)
        return self.state.spend_snapshot(active_sessions=active)

    def decide(
        self,
        questions: Sequence[Question],
        *,
        text: str = "",
        images: Sequence[ImageInput] = (),
        state: Mapping[str, Any] | None = None,
        provider: str | None = None,
        timeout_s: float = DEFAULT_DECISION_TIMEOUT_S,
        allow_training: bool = False,
        override_training_guard: bool = False,
    ) -> dict[str, Any]:
        if provider is not None:
            if provider not in self.decision_providers:
                raise ValidationError("unknown provider")
            candidates = [provider]
        else:
            candidates = [p for p in self.decision_chain if p in self.decision_providers]
        if not candidates:
            raise NoProviderAvailable("no decision providers configured", [])

        effective_allow_training = self.allow_training or (override_training_guard and allow_training)
        # Estimate worst-case request size once for budget checks.
        approx_bytes = len(text.encode("utf-8")) + sum(len(i.data) for i in images) + 256
        attempts: list[dict[str, Any]] = []
        last_no_credit = False

        for name in candidates:
            adapter = self.decision_providers[name]
            if adapter.trains_on_input and not effective_allow_training:
                attempts.append({"provider": name, "outcome": "disabled", "reason": "training provider disabled"})
                continue
            spec = self._spec_for(name)
            key = self.secrets.get(spec)
            if not key:
                attempts.append({"provider": name, "outcome": "no_key", "reason": "no key configured"})
                continue

            reserved_est = estimate_decision_cost(name, approx_bytes, input_tokens=None)
            reservation = self.state.reserve("decision", name, reserved_est)
            started = self._monotonic()
            try:
                result = adapter.decide(
                    key,
                    questions,
                    text=text,
                    images=images,
                    state=state,
                    timeout_s=timeout_s,
                )
            except ProviderError as exc:
                ms = round((self._monotonic() - started) * 1000)
                if exc.code == "bad_key":
                    self.secrets.get(spec, refresh=True)
                # Timeout may have been billed upstream; keep the conservative estimate.
                if exc.code == "timeout":
                    self.state.settle(reservation, reserved_est, count_call=True)
                else:
                    self.state.settle(reservation, 0.0, count_call=False)
                self._record_outcome(name, exc, ms)
                logger.warning("decision provider=%s outcome=%s ms=%d", name, exc.code, ms)
                attempts.append({"provider": name, "outcome": exc.code, "reason": exc.reason, "ms": ms})
                last_no_credit = exc.code == "no_credit"
                continue
            except Exception as exc:  # pragma: no cover - defensive
                ms = round((self._monotonic() - started) * 1000)
                self.state.settle(reservation, 0.0, count_call=False)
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
    ) -> dict[str, Any]:
        if not isinstance(sdp_offer, str) or not sdp_offer.strip().startswith("v=0"):
            raise ValidationError("sdp must be a valid WebRTC SDP offer starting with v=0")

        spec = self._spec_for("openai-live")
        key = self.secrets.get(spec)
        if not key:
            raise NoProviderAvailable("openai-live has no key configured", [], status=503)

        remaining = self.state.remaining("live")
        rate_per_s = self.live_rate_usd_per_min / 60.0
        max_affordable_s = int(math.floor(remaining / rate_per_s)) if rate_per_s > 0 else self.max_live_session_s
        if max_affordable_s < 15:
            raise SpendLimitExceeded("live", remaining, reserve_live_amount(60, rate_per_min=self.live_rate_usd_per_min))

        requested_s = self.max_live_session_s if max_seconds is None else int(max_seconds)
        if requested_s < 15 or requested_s > 3600:
            raise ValidationError("max_seconds must be between 15 and 3600")
        effective_s = min(requested_s, max_affordable_s)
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
            # Timeout may have opened a session upstream; retain reservation conservatively.
            if exc.code == "timeout":
                self.state.settle(reservation, reserve_usd, count_call=True)
            else:
                self.state.settle(reservation, 0.0, count_call=False)
            self._record_outcome("openai-live", exc, ms)
            logger.warning("live_session provider=openai-live outcome=%s ms=%d", exc.code, ms)
            status = 402 if exc.code == "no_credit" else 503
            raise NoProviderAvailable(
                f"openai-live refused ({exc.code})",
                [{"provider": "openai-live", "outcome": exc.code, "reason": exc.reason, "ms": ms}],
                status=status,
            ) from None

        ms = round((self._monotonic() - started_mono) * 1000)
        self._record_outcome("openai-live", None, ms)
        expires_at = started_wall + effective_s
        timer = threading.Timer(float(effective_s), self._auto_hangup, args=(created.session_id,))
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
        self.hangup_live_session(session_id)

    def hangup_live_session(self, session_id: str) -> dict[str, Any]:
        with self._sessions_lock:
            session = self._sessions.get(session_id)
            if session is None:
                return {
                    "session_id": session_id,
                    "ended": False,
                    "upstream_outcome": "unknown",
                    "duration_s": 0.0,
                    "charged_usd": 0.0,
                    "spend": self.spend_snapshot(),
                }
            if session.ended:
                return {
                    "session_id": session_id,
                    "ended": True,
                    "upstream_outcome": "already_ended",
                    "duration_s": 0.0,
                    "charged_usd": 0.0,
                    "spend": self.spend_snapshot(),
                }
            session.ended = True
            timer = session.timer
            session.timer = None

        if timer is not None:
            timer.cancel()

        key = self.secrets.get(self._spec_for("openai-live"))
        outcome = self.live_provider.hangup_session(key, session_id) if key else "unconfirmed"
        duration_s = max(0.0, self._clock() - session.started_at)
        est_charge = estimate_live_cost(duration_s, rate_per_min=self.live_rate_usd_per_min)
        # Never charge more than the reserved cap for a session ended on time.
        charged = self.state.settle(session.reservation, est_charge, count_call=True)
        logger.info(
            "live_session hangup outcome=%s duration_s=%.1f charged_usd=%.6f",
            outcome,
            duration_s,
            charged,
        )
        return {
            "session_id": session_id,
            "ended": True,
            "upstream_outcome": outcome,
            "duration_s": round(duration_s, 2),
            "charged_usd": charged,
            "spend": self.spend_snapshot(),
        }

    def create_realtime_secret(
        self,
        *,
        model: str | None = None,
        voice: str | None = None,
        instructions: str = "",
        ttl_seconds: int = MIN_LIVE_TTL_S,
        tools: list[dict[str, Any]] | None = None,
        tool_choice: str = "auto",
        timeout_s: float = DEFAULT_LIVE_TIMEOUT_S,
    ) -> dict[str, Any]:
        if type(ttl_seconds) is not int or not MIN_LIVE_TTL_S <= ttl_seconds <= MAX_LIVE_TTL_S:
            raise ValidationError(f"ttl_seconds must be an integer between {MIN_LIVE_TTL_S} and {MAX_LIVE_TTL_S}")
        spec = self._spec_for("openai-realtime")
        key = self.secrets.get(spec)
        if not key:
            raise NoProviderAvailable("openai-realtime has no key configured", [], status=503)

        reservation = self.state.reserve("live", "openai-realtime", self.realtime_estimate_usd)
        started_mono = self._monotonic()
        try:
            secret = self.realtime_provider.create_client_secret(
                key,
                model=model,
                voice=voice,
                instructions=instructions,
                ttl_seconds=ttl_seconds,
                tools=tools,
                tool_choice=tool_choice,
                timeout_s=timeout_s,
            )
        except ProviderError as exc:
            ms = round((self._monotonic() - started_mono) * 1000)
            if exc.code == "bad_key":
                self.secrets.get(spec, refresh=True)
            if exc.code == "timeout":
                self.state.settle(reservation, self.realtime_estimate_usd, count_call=True)
            else:
                self.state.settle(reservation, 0.0, count_call=False)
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
            "reserved_usd": charged,
            "spend": self.spend_snapshot(),
        }

    def close(self) -> None:
        """Hang up any active GPT-Live sessions and cancel timers on shutdown."""
        with self._sessions_lock:
            active_ids = [sid for sid, s in self._sessions.items() if not s.ended]
        for sid in active_ids:
            try:
                self.hangup_live_session(sid)
            except Exception as exc:  # pragma: no cover - defensive
                logger.warning("shutdown hangup failed err=%s", type(exc).__name__)
