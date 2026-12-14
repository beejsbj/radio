#!/usr/bin/env bash
# Ask the live plugin's history route whether a message is there, and how many times.
#
#   plugin/proof/history-check.sh BOT CLIENT_MESSAGE_ID [BASE_URL]
#
# Run it on bjslab. The device key is read from Bitwarden (COCKPIT_RADIO_DEVICE_KEY) straight into
# curl's header file descriptor: it is never printed, never in argv, never on disk.
set -euo pipefail
bot="${1:?bot}"; id="${2:?client_message_id}"
base="${3:-$("$(dirname "$0")/../../tools/local-config.sh" cockpit.backendUrl)}"
secret_id="$("$(dirname "$0")/../../tools/local-config.sh" bws.deviceKeySecretId)"  # the id of COCKPIT_RADIO_DEVICE_KEY in BWS (T-274: machine-local)
export PATH="$HOME/.local/bin:$PATH"
header() { printf 'Authorization: Bearer %s\n' "$(bjs-bws secret get "$secret_id" -o json | python3 -c 'import json,sys; print(json.load(sys.stdin)["value"])')"; }
page="$(curl -s -m 20 -H @<(header) "$base/bots/$bot/history?limit=100")"
HISTORY_PAGE="$page" python3 - "$id" <<'PY'
import json, os, sys
wanted = sys.argv[1]
page = json.loads(os.environ["HISTORY_PAGE"])
hits = [m for m in page["messages"] if m.get("client_message_id") == wanted or m["message_id"] == wanted]
print(f"history: {len(hits)} message(s) with id {wanted}")
for m in hits:
    print(f'  position {m["position"]} {m["created_at"]} {m["role"]} {m["text"][:80]!r}')
sys.exit(0 if len(hits) == 1 else 1)
PY
