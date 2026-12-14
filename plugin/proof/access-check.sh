#!/usr/bin/env bash
# T-207 criterion 4: only a valid device key works, and only on the tailnet.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/proof/access-check.sh
#
# Run it on bjslab. It issues a throwaway device key ("proof-revoked"), shows it works, revokes it,
# and shows it is refused; then shows a request with no key is refused and the listener is bound to
# the tailnet address only. No key is printed; the throwaway key file is deleted on exit.
set -euo pipefail

base=${COCKPIT_BASE:-$("$(dirname "$0")/../../tools/local-config.sh" cockpit.backendUrl)}
store=$HOME/.hermes/plugin-data/cockpit/devices.json
keyfile=$(mktemp -u /home/admin/.cache/cockpit-radio/proof-revoked.XXXXXX)
trap 'rm -f "$keyfile"' EXIT

keys() { (cd "$HOME/.hermes/plugins" && python3 -m cockpit.keys --store "$store" "$@"); }
status() { curl -s -o /dev/null -w '%{http_code}' -m 10 "$@"; }
with_key() { status -H @<(printf 'Authorization: Bearer %s\n' "$(cat "$keyfile")") "$@"; }

echo "no key:              GET /bots -> $(status "$base/bots")"
echo "malformed header:    GET /bots -> $(status -H 'Authorization: Basic eA==' "$base/bots")"
keys issue proof-revoked --key-file "$keyfile" >/dev/null
echo "throwaway key:       GET /bots -> $(with_key "$base/bots")"
keys revoke proof-revoked >/dev/null
echo "same key, revoked:   GET /bots -> $(with_key "$base/bots")"
echo "revoked, events:     GET /bots/otto/events -> $(with_key "$base/bots/otto/events")"
echo "loopback address:    GET /bots -> $(status http://127.0.0.1:8643/cockpit/v0/bots || true)"
echo "listening sockets on :8643:"
ss -ltnp | awk 'NR==1 || /:8643 /'
