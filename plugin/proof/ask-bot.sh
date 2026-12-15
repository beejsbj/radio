#!/usr/bin/env bash
# Send one message to a bot through the cockpit plugin and print its event stream until the turn
# completes. The key is read from a file and never printed.
#
#   plugin/proof/ask-bot.sh KEY_FILE BOT "text" [BASE_URL]
#   RAW_OUT=stream.sse plugin/proof/ask-bot.sh ...   # also keep the raw event stream (no key in it)
#   KIND=voice_turn plugin/proof/ask-bot.sh ...      # send it as a call turn (or voice_message); default is typed text
set -euo pipefail
key_file="${1:?key file}"; bot="${2:?bot}"; text="${3:?text}"
base="${4:-$("$(dirname "$0")/../../tools/local-config.sh" cockpit.backendUrl)}"
auth() { printf 'Authorization: Bearer %s\n' "$(cat "$key_file")"; }  # via a pipe, never argv
out="$(mktemp)"; trap 'rm -f "$out"; kill "$curl_pid" 2>/dev/null || true' EXIT
curl -sN -m 180 -H @<(auth) "$base/bots/$bot/events" > "$out" &
curl_pid=$!
sleep 1
body="$(python3 -c 'import json,sys,uuid; b = {"text": sys.argv[1], "client_message_id": "proof-"+uuid.uuid4().hex[:8]}
if sys.argv[2]: b["kind"] = sys.argv[2]
print(json.dumps(b))' "$text" "${KIND:-}")"
echo "POST $base/bots/$bot/messages -> $(curl -s -m 20 -o /dev/null -w '%{http_code}' -H @<(auth) -H 'Content-Type: application/json' -d "$body" "$base/bots/$bot/messages")"
for _ in $(seq 1 170); do
  grep -q '"type":"turn.completed"' "$out" && break
  sleep 1
done
python3 - "$out" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    if line.startswith("data: "):
        e = json.loads(line[6:])
        d = e["data"]
        detail = d.get("text") if "text" in d else d.get("state") or d.get("outcome") or ""
        print(f'{e["seq"]:>4} {e["at"]} {e["type"]:<18} {json.dumps(detail)[:160]}')
PY
if [ -n "${RAW_OUT:-}" ]; then cp "$out" "$RAW_OUT"; fi
grep -q '"type":"turn.completed"' "$out"
