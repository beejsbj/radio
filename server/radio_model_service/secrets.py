"""Secret resolution from environment, mode-0600 files, and Bitwarden Secrets Manager (bws).

Secret values are never logged, never passed on command lines, and never echoed in errors.
"""

from __future__ import annotations

import json
import logging
import os
import stat
import subprocess
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Mapping, Sequence

logger = logging.getLogger("radio_model_service.secrets")

DEFAULT_BWS_BIN = "/home/admin/.local/bin/bjs-bws"
DEFAULT_CACHE_TTL_S = 300.0
BWS_TIMEOUT_S = 15.0


@dataclass(frozen=True)
class SecretSpec:
    """Where to look up one provider credential."""

    env_vars: tuple[str, ...] = ()
    bws_project: str | None = None  # logical project key, e.g. "hermes" or "infrastructure"
    bws_key: str | None = None


class SecretStore:
    """Resolves provider keys and Radio client auth keys without logging values."""

    def __init__(
        self,
        *,
        environ: Mapping[str, str] | None = None,
        bws_bin: str = DEFAULT_BWS_BIN,
        bws_projects: Mapping[str, str] | None = None,
        bws_runner: Callable[[Sequence[str], float], str] | None = None,
        client_keys_file: Path | str | None = None,
        client_key_bws_specs: Sequence[tuple[str, str, str]] = (),
        cache_ttl_s: float = DEFAULT_CACHE_TTL_S,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._environ = environ if environ is not None else os.environ
        self._bws_bin = bws_bin
        self._bws_projects = dict(bws_projects or {})
        self._bws_runner = bws_runner or _run_bws
        self._client_keys_file = Path(client_keys_file) if client_keys_file else None
        self._client_key_bws_specs = tuple(client_key_bws_specs)
        self._cache_ttl_s = cache_ttl_s
        self._clock = clock
        self._lock = threading.Lock()
        self._project_cache: dict[str, tuple[float, dict[str, str]]] = {}
        self._refreshing: set[str] = set()
        self._stop_refresh = threading.Event()
        self._refresh_thread: threading.Thread | None = None

    def _fetch_project(self, project_name: str, *, refresh: bool = False) -> dict[str, str]:
        project_id = self._bws_projects.get(project_name)
        if not project_id:
            return {}
        now = self._clock()
        with self._lock:
            cached = self._project_cache.get(project_name)
            if cached and not refresh and (now - cached[0]) < self._cache_ttl_s:
                return cached[1]
        try:
            raw = self._bws_runner([self._bws_bin, "secret", "list", project_id], BWS_TIMEOUT_S)
            items = json.loads(raw)
        except (OSError, subprocess.SubprocessError, ValueError, TypeError) as exc:
            logger.warning("bws fetch failed for project=%s err=%s", project_name, type(exc).__name__)
            with self._lock:
                # Keep stale cache if present so a transient BWS hiccup doesn't drop running keys.
                stale = self._project_cache.get(project_name)
                return stale[1] if stale else {}
        if not isinstance(items, list):
            logger.warning("bws fetch returned non-list for project=%s", project_name)
            return {}
        parsed: dict[str, str] = {}
        for item in items:
            if not isinstance(item, Mapping):
                continue
            key = item.get("key")
            value = item.get("value")
            if isinstance(key, str) and key and isinstance(value, str) and value.strip():
                parsed[key] = value.strip()
        with self._lock:
            self._project_cache[project_name] = (self._clock(), parsed)
        logger.info("bws loaded project=%s key_count=%d", project_name, len(parsed))
        return parsed

    def preload_projects(self) -> None:
        """Load all configured BWS projects synchronously once at startup."""
        for project_name in list(self._bws_projects):
            self._fetch_project(project_name, refresh=True)

    def refresh_in_background(self, project_name: str | None) -> None:
        """Trigger a non-blocking refresh of one BWS project (at most one thread per project)."""
        if not project_name or project_name not in self._bws_projects:
            return
        with self._lock:
            if project_name in self._refreshing:
                return
            self._refreshing.add(project_name)

        def worker() -> None:
            try:
                self._fetch_project(project_name, refresh=True)
            finally:
                with self._lock:
                    self._refreshing.discard(project_name)

        threading.Thread(target=worker, daemon=True).start()

    def start_background_refresh(self, interval_s: float | None = None) -> None:
        """Periodically refresh configured BWS projects without blocking request threads."""
        period = self._cache_ttl_s if interval_s is None else float(interval_s)
        if not self._bws_projects or period <= 0:
            return
        with self._lock:
            if self._refresh_thread is not None and self._refresh_thread.is_alive():
                return
            self._stop_refresh.clear()

            def loop() -> None:
                while not self._stop_refresh.wait(period):
                    for project_name in list(self._bws_projects):
                        if self._stop_refresh.is_set():
                            return
                        self._fetch_project(project_name, refresh=True)

            t = threading.Thread(target=loop, daemon=True)
            self._refresh_thread = t
            t.start()

    def stop_background_refresh(self) -> None:
        self._stop_refresh.set()

    def get_cached(self, spec: SecretSpec) -> str | None:
        """Return env var or already-cached BWS value without ever calling Bitwarden."""
        for env_name in spec.env_vars:
            value = self._environ.get(env_name, "").strip()
            if value:
                return value
        if spec.bws_project and spec.bws_key:
            with self._lock:
                cached = self._project_cache.get(spec.bws_project)
                if cached:
                    value = cached[1].get(spec.bws_key)
                    if value:
                        return value
        return None

    def get(self, spec: SecretSpec, *, refresh: bool = False) -> str | None:
        for env_name in spec.env_vars:
            value = self._environ.get(env_name, "").strip()
            if value:
                return value
        if spec.bws_project and spec.bws_key:
            secrets = self._fetch_project(spec.bws_project, refresh=refresh)
            value = secrets.get(spec.bws_key)
            if value:
                return value
        return None

    def has_key(self, spec: SecretSpec) -> bool:
        return bool(self.get_cached(spec))

    def load_client_keys(self, *, refresh: bool = False) -> dict[str, str]:
        """Return {client_name: secret_value} for authorized Radio clients."""
        keys: dict[str, str] = {}

        # 1. Explicit env var: RADIO_MODEL_CLIENT_KEYS="name1:key1,name2:key2" or "key1,key2"
        env_raw = self._environ.get("RADIO_MODEL_CLIENT_KEYS", "").strip()
        if env_raw:
            for idx, entry in enumerate(env_raw.split(","), start=1):
                part = entry.strip()
                if not part:
                    continue
                if ":" in part:
                    name, value = part.split(":", 1)
                    name, value = name.strip(), value.strip()
                else:
                    name, value = f"env-{idx}", part
                if name and value:
                    keys[name] = value

        # 2. Optional mode-0600 file: one "name=key" or "key" per line
        if self._client_keys_file is not None and self._client_keys_file.is_file():
            try:
                mode = self._client_keys_file.stat().st_mode
                if mode & (stat.S_IRWXG | stat.S_IRWXO):
                    logger.warning("client_keys_file has broad permissions mode=%o", stat.S_IMODE(mode))
                text = self._client_keys_file.read_text(encoding="utf-8")
            except OSError as exc:
                logger.warning("client_keys_file unreadable err=%s", type(exc).__name__)
            else:
                for idx, line in enumerate(text.splitlines(), start=1):
                    stripped = line.strip()
                    if not stripped or stripped.startswith("#"):
                        continue
                    if "=" in stripped:
                        name, value = stripped.split("=", 1)
                        name, value = name.strip(), value.strip()
                    else:
                        name, value = f"file-{idx}", stripped
                    if name and value:
                        keys[name] = value

        # 3. Optional Bitwarden client keys: (client_name, bws_project, bws_key)
        for client_name, project_name, bws_key in self._client_key_bws_specs:
            secrets = self._fetch_project(project_name, refresh=refresh)
            value = secrets.get(bws_key)
            if value:
                keys[client_name] = value

        return keys


def _run_bws(cmd: Sequence[str], timeout_s: float) -> str:
    result = subprocess.run(
        list(cmd),
        check=True,
        capture_output=True,
        text=True,
        timeout=timeout_s,
    )
    return result.stdout


def default_provider_specs() -> dict[str, SecretSpec]:
    """Standard credential lookup specs (no secret IDs or values)."""
    return {
        "gemini-paid": SecretSpec(
            env_vars=("GEMINI_API_KEY",),
            bws_project="hermes",
            bws_key="GEMINI_API_KEY",
        ),
        "gemini-free": SecretSpec(
            env_vars=("DECIDE_GEMINI_API_KEY",),
            bws_project="infrastructure",
            bws_key="DECIDE_GEMINI_API_KEY",
        ),
        "jev": SecretSpec(
            env_vars=("OPENROUTER_API_KEY",),
            bws_project="infrastructure",
            bws_key="OPENROUTER_API_KEY",
        ),
        "typesafe-direct": SecretSpec(
            env_vars=("TYPESAFE_API_KEY",),
            bws_project="infrastructure",
            bws_key="TYPESAFE_API_KEY",
        ),
        "openai": SecretSpec(
            env_vars=("COCKPIT_LIVE_OPENAI_KEY",),
            bws_project="infrastructure",
            bws_key="RADIO_OPENAI_API_KEY",
        ),
    }
