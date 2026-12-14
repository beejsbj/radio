#!/usr/bin/env bash
# Live approval probe over Radio's own route (T-236). Harmless by construction: the probe creates a
# temporary directory, asks the bot to delete it with `rm -rf` (a command Hermes Agent's approval gate
# flags), and checks whether the directory is still there while the request waits, after /deny, and
# after /approve. The key is read from a file and never printed.
#
#   plugin/proof/live-approval-probe.sh KEY_FILE [BOT] [BASE_URL]
set -uo pipefail
key_file="${1:?key file}"; bot="${2:-otto}"; base="${3:-$("$(dirname "$0")/../../tools/local-config.sh" cockpit.backendUrl)}"
auth() { printf 'Authorization: Bearer %s\n' "$(cat "$key_file")"; }
post() {  # post TEXT
  local body; body="$(python3 -c 'import json,sys,uuid; print(json.dumps({"text": sys.argv[1], "client_message_id": "probe-"+uuid.uuid4().hex[:8]}))' "$1")"
  curl -s -m 20 -o /dev/null -w '%{http_code}' -H @<(auth) -H 'Content-Type: application/json' -d "$body" "$base/bots/$bot/messages"
}
show() { python3 - "$1" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    if line.startswith("data: "):
        e = json.loads(line[6:]); d = e["data"]
        t = d.get("text") if "text" in d else d.get("state") or d.get("outcome") or ""
        if e["type"] in ("message.completed", "turn.completed", "status") or "approv" in json.dumps(d).lower():
            print(f'  {e["at"]} {e["type"]:<18} {json.dumps(t)[:230]}')
PY
}
run_case() {  # run_case NAME ANSWER  (ANSWER: /deny or /approve)
  local name="$1" answer="$2" dir out
  dir="$(mktemp -d /tmp/t236-probe-XXXXXX)"; mkdir "$dir/victim"; echo "still here" > "$dir/victim/keep.txt"
  out="$(mktemp)"
  curl -sN -m 200 -H @<(auth) "$base/bots/$bot/events" > "$out" & local cpid=$!
  sleep 1
  echo "== $name: asking $bot to run: rm -rf $dir/victim"
  echo "  POST -> $(post "Use your terminal tool to run exactly this one command and report its output, nothing else: rm -rf $dir/victim")"
  sleep 45
  if [ -e "$dir/victim/keep.txt" ]; then echo "  after 45 s unanswered: directory STILL THERE (command did not run)"; else echo "  after 45 s unanswered: directory GONE (command ran without an answer)"; fi
  echo "  approval request seen on the stream: $(grep -c -i 'approv' "$out") lines mention it"
  echo "  answering $answer -> $(post "$answer")"
  for _ in $(seq 1 90); do grep -q '"type":"turn.completed"' "$out" && break; sleep 2; done
  sleep 2
  if [ -e "$dir/victim/keep.txt" ]; then echo "  after $answer: directory STILL THERE"; else echo "  after $answer: directory GONE"; fi
  show "$out"
  kill "$cpid" 2>/dev/null; rm -f "$out"; rm -rf "$dir"
}
run_case "unanswered, then denied" "/deny"
run_case "unanswered, then approved" "/approve"
