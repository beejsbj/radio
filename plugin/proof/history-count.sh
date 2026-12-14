#!/usr/bin/env bash
# Count how many messages the live plugin's history holds for one bot (a number, never any text).
#
#   plugin/proof/history-count.sh BOT [BASE_URL]
#
# Run it on bjslab. Like history-check.sh, the device key is read from Bitwarden straight into
# curl's header file descriptor: never printed, never in argv, never on disk.
set -euo pipefail
bot="${1:?bot}"
base="${2:-$("$(dirname "$0")/../../tools/local-config.sh" cockpit.backendUrl)}"
secret_id="$("$(dirname "$0")/../../tools/local-config.sh" bws.deviceKeySecretId)"  # the id of COCKPIT_RADIO_DEVICE_KEY in BWS (T-274: machine-local)
export PATH="$HOME/.local/bin:$PATH"
header() { printf 'Authorization: Bearer %s\n' "$(bjs-bws secret get "$secret_id" -o json | python3 -c 'import json,sys; print(json.load(sys.stdin)["value"])')"; }
total=0
before=""
while :; do
  url="$base/bots/$bot/history?limit=100${before:+&before=$before}"
  page="$(curl -s -m 20 -H @<(header) "$url")"
  read -r count next < <(HISTORY_PAGE="$page" python3 -c '
import json, os
p = json.loads(os.environ["HISTORY_PAGE"])
print(len(p["messages"]), p["next_before"] if p["next_before"] is not None else "")
')
  total=$((total + count))
  [ -n "${next:-}" ] || break
  before="$next"
done
echo "$bot: $total messages in history"
