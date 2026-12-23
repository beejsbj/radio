# Radio Model Service

Small, zero-dependency Python HTTP service that keeps hosted AI provider keys on `bjslab` so Radio on the phone never holds a provider key.

- **Decision requests** (`POST /v1/decisions`): typed `predicate`, `choice`, and `score` questions using Freefall's `Question` / `Answer` contract (`src/freefall/decide/base.py`), returning the provider name, model, elapsed time, answers, and conservative cost estimate.
- **GPT-Live WebRTC** (`POST /v1/live/sessions`, `POST /v1/live/sessions/{id}/hangup`): takes the phone's WebRTC SDP offer, exchanges it with OpenAI (`POST /v1/live/sessions`, client delegation), returns the SDP answer, and hangs up automatically at the spending/time limit.
- **Realtime fallback** (`POST /v1/realtime/client_secrets`): issues a short-lived client secret (`ek_...`) matching `radio-v1:plugin/cockpit/live.py`.
- **No Hermes plugin required**: reads provider keys from environment variables or Bitwarden Secrets Manager (`bws`) directly.

## Security & privacy

- **Private network only.** Refuses wildcard binds (`0.0.0.0`, `::`, `""`) unless `--allow-public-bind` is explicitly passed. Defaults to `127.0.0.1:18644`.
- **Client auth.** Every `/v1/*` route requires Radio's client key via `Authorization: Bearer <key>` or `X-Radio-Key: <key>` (constant-time check). `GET /healthz` is an unauthenticated liveness check returning only `{"ok": true, "service": "radio-model-service"}`.
- **Zero-leak logging.** Request query strings, headers, keys, prompt text, state, images, SDP offers/answers, ephemeral credentials, and raw upstream error bodies are never logged.
- **Training-tier guard.** Providers that may train on input (`gemini-free`) are disabled by default and never receive fallback traffic unless `allow_training: true` is explicitly set in the server config.
- **All `/v1/*` responses send `Cache-Control: no-store`.**

## Provider states

`GET /v1/providers` reports each provider as one of:

| State | Meaning |
| --- | --- |
| `ready` | Last real call succeeded |
| `no_key` | No key found in env or Bitwarden |
| `no_credit` | Last real call hit `credit_balance_exhausted`, HTTP 402, `insufficient_quota`, or spend limit |
| `failing` | Last real call failed for another reason (timeout, malformed, bad key, unreachable, HTTP error) |
| `not_checked` | A key exists, but no real call has been made yet (a key alone never shows as `ready`) |

Each entry also includes `last_real_call_at` (ISO 8601 UTC or `null`), `last_latency_ms`, `trains_on_input`, `enabled`, and a short safe `reason`. States and spending totals persist across restarts in `~/.local/state/radio-model-service/state.json` (mode `0600`, atomic write).

## Spending limits

- Default Live limit: **`$10.00`** total (shared across GPT-Live and Realtime).
- Default Decision limit: **`$5.00`**.
- Default Total limit: **`$15.00`**.
- Unknown costs are **estimated high**:
  - GPT-Live: `$0.10/min` (minimum `$0.05` per session), reserved up front for `max_seconds` and capped to the remaining Live budget; a timer calls hangup when the limit is reached.
  - Realtime client secret: `$0.50` per minted secret (server cannot observe exact call duration).
  - Decision calls: `$0.50-$2.00` per 1M input tokens when usage is returned, or at least `$0.005` when usage is missing.
  - Timeouts retain their conservative reservation because the upstream call may have been billed.
- Requests past the limit return HTTP `402` with `error.code = "spend_limit_reached"`.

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
  "default_decision_chain": ["gemini-paid", "jev", "openai-decisions", "typesafe-direct"],
  "allow_training": false
}
```

### `GET /v1/spend` (auth)
Response `200`: `{"live": {...}, "decision": {...}, "total": {...}, "active_live_sessions": 0, "updated_at": "..."}`.

### `POST /v1/decisions` (auth)
Request:
```json
{
  "text": "Open the clock",
  "state": {},
  "images": [{"data": "<base64>", "mime_type": "image/jpeg"}],
  "questions": [
    {"name": "addressed_to_agent", "kind": "predicate", "instructions": "..."},
    {"name": "target", "kind": "choice", "instructions": "...", "options": ["clock", "notes"]},
    {"name": "risk", "kind": "score", "instructions": "...", "levels": 5}
  ],
  "provider": "gemini-paid",
  "timeout_s": 10.0
}
```
Response `200`: `{"provider": "...", "model": "...", "ms": 180, "answers": [...], "estimated_cost_usd": 0.0005, "attempts": [...]}`.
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
Response `200`: `{"session_id": "...", "ended": true, "upstream_outcome": "confirmed", "duration_s": 12.4, "charged_usd": 0.05, "spend": {...}}`.

### `POST /v1/realtime/client_secrets` (auth)
Request:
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
Response `200`: `{"provider": "openai-realtime", "credential": "ek_...", "expires_at": "...", "model": "gpt-realtime-2.1", "url": "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1", "reserved_usd": 0.5, "spend": {...}}`.

## Reaching it from the Galaxy S10

The S10 has no Tailscale, so it reaches the loopback listener on `bjslab` over a local tunnel (never open to the internet):

1. **Via `adb reverse`** (when ADB is connected):
   ```sh
   # From bjslab (holding the phone lock and with ANDROID_SERIAL set to the S10):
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
  "decision_limit_usd": 5.0,
  "total_limit_usd": 15.0,
  "allow_training": false
}
```

Deploy with systemd user unit (`server/systemd/radio-model-service.service`):

```sh
mkdir -p ~/.local/share/radio-model-service ~/.config/systemd/user
cp -r server/radio_model_service ~/.local/share/radio-model-service/
cp server/systemd/radio-model-service.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now radio-model-service.service
```

## Running tests

```sh
cd server
python3 -m unittest discover -s tests -v
```
