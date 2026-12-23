"""CLI entry point for Radio's model service."""

from __future__ import annotations

import argparse
import json
import logging
import os
import secrets as py_secrets
import signal
import sys
import threading
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from .http_server import RadioHTTPServer
from .providers import (
    DEFAULT_DECISION_TIMEOUT_S,
    GeminiDecisionsProvider,
    JevDecisionsProvider,
    OpenAIDecisionsProvider,
    OpenAIGptLiveProvider,
    OpenAIRealtimeProvider,
)
from .secrets import DEFAULT_BWS_BIN, SecretStore, default_provider_specs
from .service import (
    DEFAULT_DECISION_CHAIN,
    DEFAULT_DECISION_DEADLINE_S,
    DEFAULT_MAX_LIVE_SESSION_S,
    DEFAULT_NO_CREDIT_COOLDOWN_S,
    ModelService,
    NoProviderAvailable,
)
from .spend import (
    CorruptStateError,
    DEFAULT_DECISION_LIMIT_USD,
    DEFAULT_LIVE_LIMIT_USD,
    DEFAULT_TOTAL_LIMIT_USD,
    LIVE_ESTIMATE_USD_PER_MIN,
    REALTIME_SECRET_ESTIMATE_USD,
    StateStore,
)
from .types import Question

DEFAULT_CONFIG_PATH = Path.home() / ".config" / "radio-model-service" / "config.json"
DEFAULT_STATE_PATH = Path.home() / ".local" / "state" / "radio-model-service" / "state.json"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 18644


def _load_config(path: Path | None) -> dict[str, Any]:
    if path is None or not path.is_file():
        return {}
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError("config file must contain a JSON object")
    return data


def _build_service(cfg: dict[str, Any], *, state_path: Path | None = None) -> tuple[ModelService, SecretStore]:
    bws_projects = cfg.get("bws_projects") if isinstance(cfg.get("bws_projects"), dict) else {}
    bws_bin = str(cfg.get("bws_bin") or DEFAULT_BWS_BIN)
    client_keys_file = cfg.get("client_keys_file")
    raw_bws_clients = cfg.get("client_key_bws_specs") or []
    bws_client_specs = [
        (str(entry["name"]), str(entry["project"]), str(entry["key"]))
        for entry in raw_bws_clients
        if isinstance(entry, dict) and entry.get("name") and entry.get("project") and entry.get("key")
    ]
    store = SecretStore(
        bws_bin=bws_bin,
        bws_projects={str(k): str(v) for k, v in bws_projects.items()},
        client_keys_file=client_keys_file,
        client_key_bws_specs=bws_client_specs,
    )
    resolved_state = state_path or Path(cfg.get("state_path") or DEFAULT_STATE_PATH)
    live_limit = float(cfg.get("live_limit_usd", DEFAULT_LIVE_LIMIT_USD))
    decision_limit = float(cfg.get("decision_limit_usd", DEFAULT_DECISION_LIMIT_USD))
    total_limit = float(cfg.get("total_limit_usd", DEFAULT_TOTAL_LIMIT_USD))
    state = StateStore(
        resolved_state,
        live_limit_usd=live_limit,
        decision_limit_usd=decision_limit,
        total_limit_usd=total_limit,
    )
    models = cfg.get("models") if isinstance(cfg.get("models"), dict) else {}
    decision_providers = {
        "gemini-paid": GeminiDecisionsProvider(
            "gemini-paid",
            model=str(models.get("gemini_paid") or "gemini-decision-2"),
            trains_on_input=False,
        ),
        "jev": JevDecisionsProvider(
            "jev",
            model=str(models.get("jev") or "typesafe/jev-1.13"),
            openrouter=True,
            trains_on_input=False,
        ),
        "openai-decisions": OpenAIDecisionsProvider(
            "openai-decisions",
            model=str(models.get("openai_decisions") or "gpt-6-luna"),
            trains_on_input=False,
        ),
        "typesafe-direct": JevDecisionsProvider(
            "typesafe-direct",
            base_url="https://api.typesafe.ai/v1",
            model=str(models.get("typesafe_direct") or "jev-latest"),
            openrouter=False,
            trains_on_input=False,
        ),
        "gemini-free": GeminiDecisionsProvider(
            "gemini-free",
            model=str(models.get("gemini_free") or "gemini-decision-2"),
            trains_on_input=True,
        ),
    }
    live_provider = OpenAIGptLiveProvider(
        model=str(models.get("openai_live") or "gpt-live-1.1"),
        voice=str(cfg.get("live_voice") or "cedar"),
    )
    realtime_provider = OpenAIRealtimeProvider(
        model=str(models.get("openai_realtime") or "gpt-realtime-2.1"),
        voice=str(cfg.get("realtime_voice") or "marin"),
    )
    chain = cfg.get("decision_chain") or list(DEFAULT_DECISION_CHAIN)
    service = ModelService(
        secrets=store,
        state=state,
        decision_providers=decision_providers,
        secret_specs=default_provider_specs(),
        decision_chain=[str(x) for x in chain],
        allow_training=bool(cfg.get("allow_training", True)),
        decision_timeout_s=float(cfg.get("decision_timeout_s", DEFAULT_DECISION_TIMEOUT_S)),
        decision_deadline_s=float(cfg.get("decision_deadline_s", DEFAULT_DECISION_DEADLINE_S)),
        no_credit_cooldown_s=float(cfg.get("no_credit_cooldown_s", DEFAULT_NO_CREDIT_COOLDOWN_S)),
        live_provider=live_provider,
        realtime_provider=realtime_provider,
        live_rate_usd_per_min=float(cfg.get("live_rate_usd_per_min", LIVE_ESTIMATE_USD_PER_MIN)),
        realtime_estimate_usd=float(cfg.get("realtime_estimate_usd", REALTIME_SECRET_ESTIMATE_USD)),
        max_live_session_s=int(cfg.get("max_live_session_s", DEFAULT_MAX_LIVE_SESSION_S)),
    )
    return service, store


def _parse_listen_list(cfg: dict[str, Any], args: argparse.Namespace) -> list[tuple[str, int]]:
    if args.listen:
        raw_list = args.listen
    elif args.host or args.port:
        raw_list = [f"{args.host or DEFAULT_HOST}:{args.port or DEFAULT_PORT}"]
    elif isinstance(cfg.get("listen"), list) and cfg["listen"]:
        raw_list = [str(item) for item in cfg["listen"]]
    else:
        host = str(cfg.get("host") or DEFAULT_HOST)
        port = int(cfg.get("port") or DEFAULT_PORT)
        raw_list = [f"{host}:{port}"]
    out: list[tuple[str, int]] = []
    for item in raw_list:
        host, sep, port_str = item.rpartition(":")
        if not sep:
            raise ValueError(f"invalid listen address {item!r}; expected HOST:PORT")
        host = host.strip("[]")
        out.append((host, int(port_str)))
    return out


def _cmd_serve(args: argparse.Namespace) -> int:
    cfg = _load_config(Path(args.config) if args.config else DEFAULT_CONFIG_PATH)
    try:
        service, store = _build_service(cfg, state_path=Path(args.state) if args.state else None)
    except CorruptStateError as exc:
        logging.getLogger("radio_model_service").error("%s", exc)
        return 2

    service.secrets.preload_projects()
    service.secrets.start_background_refresh()
    service.recover_open_sessions()
    listeners = _parse_listen_list(cfg, args)
    allow_public = bool(args.allow_public_bind or cfg.get("allow_public_bind", False))

    servers: list[RadioHTTPServer] = []
    threads: list[threading.Thread] = []
    stop_event = threading.Event()

    def handle_signal(signum: int, _frame: Any) -> None:
        logging.getLogger("radio_model_service").info("received signal=%d shutting down", signum)
        stop_event.set()
        for srv in servers:
            threading.Thread(target=srv.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, handle_signal)
    signal.signal(signal.SIGINT, handle_signal)

    try:
        for host, port in listeners:
            srv = RadioHTTPServer(
                (host, port),
                service,
                store.load_client_keys,
                allow_public_bind=allow_public,
            )
            servers.append(srv)
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            threads.append(t)
            logging.getLogger("radio_model_service").info("listening on port=%d", srv.server_address[1])

        while not stop_event.is_set():
            stop_event.wait(0.5)
    finally:
        service.close()
        for srv in servers:
            srv.server_close()
    return 0


def _cmd_status(args: argparse.Namespace) -> int:
    cfg = _load_config(Path(args.config) if args.config else DEFAULT_CONFIG_PATH)
    service, store = _build_service(cfg, state_path=Path(args.state) if args.state else None)
    store.preload_projects()
    print(json.dumps({"providers": service.status_snapshot()["providers"], "spend": service.spend_snapshot()}, indent=2))
    return 0


def _probe_via_http(url: str, target: str, key: str) -> tuple[bool, int, dict[str, Any]]:
    body = json.dumps({
        "text": "Hello there.",
        "words_only": True,
        "provider": target,
        "questions": [{"name": "is_greeting", "kind": "predicate", "instructions": "Is the text a greeting?", "screen_derived": False}],
        "timeout_s": 10.0,
    }).encode("utf-8")
    req = urllib.request.Request(
        f"{url.rstrip('/')}/v1/decisions",
        data=body,
        method="POST",
        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            return True, int(resp.status), json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            payload = json.loads(exc.read().decode("utf-8"))
        finally:
            exc.close()
        return False, int(exc.code), payload


def _cmd_probe(args: argparse.Namespace) -> int:
    """Make at most one minimal synthetic words_only call for a provider (through running service when up)."""
    cfg = _load_config(Path(args.config) if args.config else DEFAULT_CONFIG_PATH)
    service, store = _build_service(cfg, state_path=Path(args.state) if args.state else None)
    target = args.provider

    url = args.url or f"http://{DEFAULT_HOST}:{int(cfg.get('port') or DEFAULT_PORT)}"
    client_keys = store.load_client_keys()
    if client_keys and not args.direct:
        key = next(iter(client_keys.values()))
        try:
            ok, status, payload = _probe_via_http(url, target, key)
        except urllib.error.URLError as exc:
            if not isinstance(exc.reason, ConnectionRefusedError):
                print(json.dumps({"provider": target, "ok": False, "error": "ambiguous_http_failure"}, indent=2))
                return 1
        except (OSError, ValueError):
            print(json.dumps({"provider": target, "ok": False, "error": "ambiguous_http_failure"}, indent=2))
            return 1
        else:
            print(json.dumps({"provider": target, "ok": ok, "http_status": status, "result": payload}, indent=2))
            return 0 if ok else 1

    # Fallback only when connection was refused (service is stopped) or --direct was passed.
    store.preload_projects()
    q = [Question(name="is_greeting", kind="predicate", instructions="Is the text a greeting?", screen_derived=False)]
    try:
        result = service.decide(q, text="Hello there.", provider=target, words_only=True, timeout_s=10.0)
    except NoProviderAvailable as exc:
        print(json.dumps({"provider": target, "ok": False, "attempts": exc.attempts}, indent=2))
        return 1
    print(json.dumps({"provider": target, "ok": True, "model": result["model"], "ms": result["ms"], "answers": result["answers"]}, indent=2))
    return 0


def _cmd_generate_key(args: argparse.Namespace) -> int:
    """Write a newly generated client key to a mode-0600 file without printing it."""
    dest = Path(args.output)
    dest.parent.mkdir(parents=True, exist_ok=True)
    token = py_secrets.token_urlsafe(32)
    fd = os.open(str(dest), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            if args.name:
                handle.write(f"{args.name}={token}\n")
            else:
                handle.write(f"{token}\n")
    except BaseException:
        raise
    print(f"wrote client key to {dest} (mode 0600)")
    return 0


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
        stream=sys.stderr,
    )
    parser = argparse.ArgumentParser(prog="radio-model-service")
    parser.add_argument("--config", default=str(DEFAULT_CONFIG_PATH), help="Path to JSON config file")
    parser.add_argument("--state", default=None, help="Override persistent state JSON path")
    sub = parser.add_subparsers(dest="command", required=True)

    p_serve = sub.add_parser("serve", help="Run the private HTTP server")
    p_serve.add_argument("--host", default=None)
    p_serve.add_argument("--port", type=int, default=None)
    p_serve.add_argument("--listen", action="append", default=None, help="HOST:PORT (repeatable)")
    p_serve.add_argument("--allow-public-bind", action="store_true")
    p_serve.set_defaults(func=_cmd_serve)

    p_status = sub.add_parser("status", help="Print provider states and spending totals")
    p_status.set_defaults(func=_cmd_status)

    p_probe = sub.add_parser("probe", help="Run one synthetic words_only decision call for a provider")
    p_probe.add_argument("provider")
    p_probe.add_argument("--url", default=None, help="Running service URL")
    p_probe.add_argument("--direct", action="store_true", help="Call provider directly under state file lock")
    p_probe.set_defaults(func=_cmd_probe)

    p_gen = sub.add_parser("generate-key", help="Generate a client key into a mode-0600 file")
    p_gen.add_argument("output")
    p_gen.add_argument("--name", default="")
    p_gen.set_defaults(func=_cmd_generate_key)

    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
