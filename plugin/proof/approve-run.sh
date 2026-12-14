#!/usr/bin/env bash
# T-222's end-to-end proof: ask a bot to run a harmless command that Hermes Agent holds for approval,
# approve it through the same route Radio's approval card uses, and check the run then finishes.
# The key is read from a file and never printed.
#
#   plugin/proof/approve-run.sh KEY_FILE BOT [BASE_URL]
#   RAW_OUT=stream.sse plugin/proof/approve-run.sh ...   # also keep the raw event stream (no key in it)
#
# The command is `mkdir -p /tmp/cockpit-t222 && rm -r /tmp/cockpit-t222`: `rm -r` is one of Hermes
# Agent's dangerous patterns, so the run stops for approval, and it removes only what it just made.
set -euo pipefail
key_file="${1:?key file}"; bot="${2:?bot}"
base="${3:-$("$(dirname "$0")/../../tools/local-config.sh" cockpit.backendUrl)}"
dir=/tmp/cockpit-t222
auth() { printf 'Authorization: Bearer %s\n' "$(cat "$key_file")"; }  # via a pipe, never argv
out="$(mktemp)"; trap 'rm -f "$out"; kill "$curl_pid" 2>/dev/null || true' EXIT
curl -sN -m 300 -H @<(auth) "$base/bots/$bot/events" > "$out" &
curl_pid=$!
sleep 1

text="Use your terminal tool to run exactly this one command, as written: mkdir -p $dir && rm -r $dir — then reply with just the word done."
body="$(python3 -c 'import json,sys,uuid; print(json.dumps({"text": sys.argv[1], "client_message_id": "proof-"+uuid.uuid4().hex[:8]}))' "$text")"
echo "POST $base/bots/$bot/messages -> $(curl -s -m 20 -o /dev/null -w '%{http_code}' -H @<(auth) -H 'Content-Type: application/json' -d "$body" "$base/bots/$bot/messages")"

field() {  # field TYPE KEY: KEY of the first TYPE event on the stream so far
  python3 - "$out" "$1" "$2" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    if line.startswith("data: "):
        e = json.loads(line[6:])
        if e["type"] == sys.argv[2]:
            print(e["data"].get(sys.argv[3], ""))
            break
PY
}

approval=""
for _ in $(seq 1 150); do
  approval="$(field approval.requested approval_id)"
  [ -n "$approval" ] && break
  grep -q '"type":"turn.completed"' "$out" && break
  sleep 1
done
if [ -z "$approval" ]; then
  echo "no approval.requested arrived"
else
  echo "approval.requested $approval, command: $(field approval.requested command)"
  # The card's tap: the app's HermesBackend.answerApproval posts exactly this.
  echo "POST $base/bots/$bot/approvals/$approval {\"choice\":\"once\"} -> $(curl -s -m 20 -o /dev/null -w '%{http_code}' -H @<(auth) -H 'Content-Type: application/json' -d '{"choice":"once"}' "$base/bots/$bot/approvals/$approval")"
fi

for _ in $(seq 1 150); do
  grep -q '"type":"turn.completed"' "$out" && break
  sleep 1
done
python3 - "$out" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    if line.startswith("data: "):
        e = json.loads(line[6:])
        d = e["data"]
        detail = next((d[k] for k in ("text", "label", "command", "outcome", "state") if d.get(k)), "")
        extra = f' choice={d["choice"]}' if "choice" in d and isinstance(d["choice"], str) else ""
        print(f'{e["seq"]:>4} {e["at"]} {e["type"]:<18} {json.dumps(detail)[:140]}{extra}')
PY
if [ -n "${RAW_OUT:-}" ]; then cp "$out" "$RAW_OUT"; fi
[ -e "$dir" ] && echo "$dir still exists" || echo "$dir does not exist (made and removed, or never made)"
[ -n "$approval" ] && grep -q '"type":"approval.resolved"' "$out" && grep -q '"type":"turn.completed"' "$out"
