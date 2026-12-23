# Radio Model Service

Small, zero-dependency Python HTTP service that keeps hosted AI provider keys on `bjslab` so Radio on the phone never holds a provider key.

- **Decision requests** (`POST /v1/decisions`): typed `predicate`, `choice`, and `score` questions using Freefall's `Question` / `Answer` contract (`src/freefall/decide/base.py`), returning the provider name, model, elapsed time, answers, and conservative cost estimate.
- **GPT-Live WebRTC** (`POST /v1/live/sessions`, `POST /v1/live/sessions/{id}/hangup`): takes the phone's WebRTC SDP offer, exchanges it with OpenAI (`POST /v1/live/sessions`, client delegation), returns the SDP answer, persists the session ID and deadline with its reservation, and closes it via OpenAI's sideband WebSocket (`wss://api.openai.com/v1/live/sessions/{id}/attach`, `session.close` → `session.closed`) at hangup, startup recovery, or the spending/time limit.
- **Realtime fallback** (`POST /v1/realtime/client_secrets`): issues a short-lived client secret (`ek_...`) with a fixed `60 s` TTL for the configured model only.
- **No Hermes plugin required**: reads provider keys from environment variables or Bitwarden Secrets Manager (`bws`) directly.

## Security & privacy

- **Private network only.** Refuses wildcard binds (`0.0.0.0`, `::`, `""`) and public IP addresses unless `--allow-public-bind` is explicitly passed. Defaults to `127.0.0.1:18644`.
- **Dedicated Radio OpenAI key.** `openai-decisions`, `openai-live`, and `openai-realtime` use only `COCKPIT_LIVE_OPENAI_KEY` (env) or `RADIO_OPENAI_API_KEY` (Bitwarden Infrastructure project). No fallback to any other app's key.
- **Client auth.** Every `/v1/*` route requires Radio's client key via `Authorization: Bearer <key>` or `X-Radio-Key: <key>` (constant-time check). `GET /healthz` is an unauthenticated liveness check returning only `{"ok": true, "service": "radio-model-service"}`.
- **Zero-leak logging.** `BaseHTTPRequestHandler.log_message` is suppressed so nothing writes raw request lines or query strings to stderr; structured logs never include keys, headers, query strings, prompt text, state, images, SDP offers/answers, ephemeral credentials, or raw upstream error bodies.
- **Free-tier `words_only` guard.** `gemini-free` (which may train on input) is **enabled by default as the last fallback**, strictly for explicit `words_only: true` requests containing only spoken words and questions with no screen content. The server skips `gemini-free` unless `words_only` is `true`, `images` is empty, `state` is empty/`null`, and every question says `screen_derived: false` (leaving it out counts as screen content), and still strips `images` and `state` before calling the adapter.
- **All `/v1/*` responses send `Cache-Control: no-store`.**

## Provider states

`GET /v1/providers` reports each provider as one of:

| State | Meaning |
| --- | --- |
| `ready` | Last real call succeeded (a single refused answer does not mark a provider failing) |
| `no_key` | No key found in env or Bitwarden |
| `no_credit` | Last real call hit `credit_balance_exhausted`, HTTP 402, `insufficient_quota`, or spend limit |
| `failing` | Last real call failed for another reason (timeout, malformed, bad key, unreachable, HTTP error) |
| `not_checked` | A key exists, but no real call has been made yet (a key alone never shows as `ready`) |

Each entry also includes `last_real_call_at` (ISO 8601 UTC or `null`), `last_latency_ms`, `trains_on_input`, `enabled`, and a short safe `reason`. States, open live sessions (with IDs and deadlines), and spending totals persist across restarts in `~/.local/state/radio-model-service/state.json` (mode `0600`, atomic write, cross-process `flock`). The service **refuses to start** if the state file is corrupt.

## Spending limits & session close caveats

- Default Live limit: **`$10.00`** total (shared across GPT-Live and Realtime).
- Default Decision limit: **`$1.00`** total.
- Default Total limit: **`$11.00`**.
- **Realtime limit is an estimate:** a minted client secret has a fixed `60 s` TTL, but a session opened with it can outlive the secret's TTL and the server does not observe the session's actual duration. Each secret reserves `$0.50` up front.
- **GPT-Live WebRTC server-side close:** `POST /v1/live/sessions/{id}/hangup` is documented for SIP calls; for WebRTC sessions, this service attaches to OpenAI's sideband WebSocket (`/v1/live/sessions/{id}/attach`), sends `{"type": "session.close"}`, and waits for `{"type": "session.closed"}`. **Note:** this path is tested against a fake WebSocket server and has not been proved live because no dedicated `RADIO_OPENAI_API_KEY` with prepaid credit is configured yet.
- **Unconfirmed hangup:** manual hangup retries (default 3 times) and keeps the session and its reserved money open when unconfirmed (`ended: false`). When the deadline timer fires, shutdown runs, or startup recovery sees an orphaned session, unconfirmed close charges the **full reservation**.
- **Reservations released only on definite refusal:** HTTP 4xx (excluding 408) and `no_credit` release the reservation. Dropped connections, timeouts, 5xx responses, and unreadable success bodies keep the full charge; if a malformed live reply still carries a `session.id`, the service attempts to close it.
- **Unknown costs are estimated high:** GPT-Live uses `$0.10/min` (minimum `$0.05`); decisions count `text`, `state`, `images`, and all `questions` in the byte estimate (floor `$0.005` when token usage is missing). `max_live_session_s` (default `600 s`) is a hard ceiling.

## Decision timing

- Per-provider default timeout: **`2.0 s`** (`decision_timeout_s`).
- Overall default deadline: **`5.0 s`** (`decision_deadline_s`).
- `no_credit` cooldown: **`300 s`** (`no_credit_cooldown_s`) — chained requests skip a provider known to be out of credit during the cooldown window (explicit single-provider requests still re-check immediately).

## Endpoints

### `GET /healthz`
Unauthenticated liveness check.
Response `200`: `{"ok": true, "service": "radio-model-service"}`.

### `GET /v1/providers` (auth)
Response `200`:
```json
{
  "providers": {
    "gemini-paid": {
      "name": "gemini-paid",
      "kind": "decision",
      "model": "gemini-decision-2",
      "state": "not_checked",
      "reason": "not yet checked with a real call",
      "trains_on_input": false,
      "enabled": true,
      "last_real_call_at": null,
      "last_latency_ms": null
    }
  },
  "default_decision_chain": ["gemini-paid", "jev", "openai-decisions", "typesafe-direct", "gemini-free"],
  "allow_training": true,
  "decision_timeout_s": 2.0,
  "decision_deadline_s": 5.0,
  "no_credit_cooldown_s": 300.0
}
```

### `GET /v1/spend` (auth)
Response `200`: `{"live": {...}, "decision": {...}, "total": {...}, "active_live_sessions": 0, "updated_at": "..."}`.

### `POST /v1/decisions` (auth)
Request:
```json
{
  "text": "Open the clock",
  "words_only": true,
  "state": {},
  "images": [{"data": "<base64>", "mime_type": "image/jpeg"}],
  "questions": [
    {"name": "addressed_to_agent", "kind": "predicate", "instructions": "...", "screen_derived": false},
    {"name": "target", "kind": "choice", "instructions": "...", "options": ["clock", "notes"], "screen_derived": false},
    {"name": "risk", "kind": "score", "instructions": "...", "levels": 5, "screen_derived": false}
  ],
  "provider": "gemini-paid",
  "timeout_s": 2.0,
  "deadline_s": 5.0
}
```
Response `200`:
```json
{
  "provider": "jev",
  "model": "typesafe/jev-1.13",
  "ms": 168,
  "answers": [
    {
      "name": "addressed_to_agent",
      "kind": "predicate",
      "probability": 0.98,
      "choice": null,
      "probabilities": null,
      "score": null,
      "latency_ms": 168.0,
      "backend": "openrouter:typesafe/jev-1.13",
      "confidence": null,
      "refused": false,
      "refusal_reason": null
    }
  ],
  "estimated_cost_usd": 0.000143,
  "attempts": [{"provider": "jev", "outcome": "ok", "ms": 168}]
}
```
Errors: `400` bad request, `401` unauthorized, `402` `spend_limit_reached` or `no_credit`, `503` `provider_unavailable`.

### `POST /v1/live/sessions` (auth)
Request:
```json
{
  "sdp": "v=0\r\n...",
  "model": "gpt-live-1.1",
  "voice": "cedar",
  "instructions": "...",
  "input": [],
  "max_seconds": 300
}
```
Response `201`:
```json
{
  "session": {"id": "sess_..."},
  "transport": {"type": "webrtc", "sdp": "v=0\r\n..."},
  "provider": "openai-live",
  "model": "gpt-live-1.1",
  "max_seconds": 300,
  "expires_at": "2026-12-23T01:50:00Z",
  "reserved_usd": 0.5,
  "spend": {...}
}
```

### `POST /v1/live/sessions/{session_id}/hangup` (auth)
Response `200`: `{"session_id": "...", "ended": true, "upstream_outcome": "confirmed"|"unconfirmed"|"already_ended"|"unknown"|"closing", "duration_s": 12.4, "charged_usd": 0.05, "spend": {...}}`.

### `POST /v1/realtime/client_secrets` (auth)
Request (`ttl_seconds` is fixed at `60` and `model`, if provided, must match the configured model):
```json
{
  "model": "gpt-realtime-2.1",
  "voice": "marin",
  "instructions": "...",
  "ttl_seconds": 60,
  "tools": [],
  "tool_choice": "auto"
}
```
Response `200`: `{"provider": "openai-realtime", "credential": "ek_...", "expires_at": "...", "model": "gpt-realtime-2.1", "url": "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1", "ttl_seconds": 60, "reserved_usd": 0.5, "spend": {...}}`.

## Reaching it from the Galaxy S10

The S10 has no Tailscale, so it reaches the loopback listener on `bjslab` over a local tunnel (never open to the internet):

1. **Via `adb reverse`** (when ADB is connected):
   ```sh
   adb -s "$ANDROID_SERIAL" reverse tcp:18644 tcp:18644
   ```
   The phone then calls `http://127.0.0.1:18644`.

2. **Via SSH reverse tunnel** (when Termux SSH is reachable, e.g. from `bjslab`):
   ```sh
   ssh -N -o BatchMode=yes -o ExitOnForwardFailure=yes -R 127.0.0.1:18644:127.0.0.1:18644 s10
   ```
   The phone then calls `http://127.0.0.1:18644`.

Do not expose this service via Funnel, Cloudflare Tunnel, or router forwarding.

## Configuration & deployment on `bjslab`

Keep machine-local settings (bind addresses, Bitwarden project IDs, client key file path) in `~/.config/radio-model-service/config.json` (mode `0600`, outside git):

```json
{
  "listen": ["127.0.0.1:18644"],
  "bws_bin": "/home/admin/.local/bin/bjs-bws",
  "bws_projects": {
    "hermes": "<hermes-project-id>",
    "infrastructure": "<infrastructure-project-id>"
  },
  "client_keys_file": "/home/admin/.config/radio-model-service/client-keys",
  "client_key_bws_specs": [
    {"name": "s10-test", "project": "infrastructure", "key": "RADIO_MODEL_S10_TEST_KEY"}
  ],
  "live_limit_usd": 10.0,
  "decision_limit_usd": 1.0,
  "total_limit_usd": 11.0,
  "decision_timeout_s": 2.0,
  "decision_deadline_s": 5.0,
  "no_credit_cooldown_s": 300.0,
  "allow_training": true
}
```

Deploy or update with systemd user unit (`server/systemd/radio-model-service.service`):

```sh
mkdir -p ~/.local/share/radio-model-service ~/.config/systemd/user
cp -r server/radio_model_service ~/.local/share/radio-model-service/
cp server/systemd/radio-model-service.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now radio-model-service.service
# When updating code or config on an already-running service, restart it:
systemctl --user restart radio-model-service.service
```

To revoke a client key, remove or replace its line in `/home/admin/.config/radio-model-service/client-keys` (and delete or rotate the matching Bitwarden entry if configured, e.g. `RADIO_MODEL_S10_TEST_KEY`), then run:

```sh
systemctl --user restart radio-model-service.service
```

## Running tests

```sh
cd server
python3 -m unittest discover -s tests -v
```
