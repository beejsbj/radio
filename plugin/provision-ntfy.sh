#!/usr/bin/env bash
# Give the cockpit plugin its own way to publish to Burooj's ntfy server, on bjslab (T-221).
#
#   plugin/provision-ntfy.sh
#
# Creates the ntfy user `cockpit-radio` with write-only access to UnifiedPush topics (`up*`, the
# names the ntfy app makes at random for each registration) and nothing else, makes one access
# token for it, and stores the token in Bitwarden as NTFY_COCKPIT_RADIO_TOKEN (infrastructure
# project). The token and the user's password are never printed and never written anywhere but
# BWS: the password is random and thrown away, so the token is the only way in. The plugin reads
# the token from BWS when it first needs it (`ntfy_token_secret_id` in the platform config).
#
# Prints the BWS secret id to put in the config, which is not a secret. Run it once; running it
# again adds a second token (the first keeps working until removed, see below).
#
# Undo, from the ntfy handbook page (bjslab/services/ntfy):
#   C=$(docker ps --filter name=8youv4dvyumkvk5vam8jmshe --format '{{.Names}}')
#   docker exec "$C" ntfy user del cockpit-radio     # removes its access and tokens
#   then delete NTFY_COCKPIT_RADIO_TOKEN from BWS.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
container="$(docker ps --filter name=8youv4dvyumkvk5vam8jmshe --format '{{.Names}}')"
[ -n "$container" ] || { echo "the ntfy container is not running" >&2; exit 1; }
work="$(mktemp -d)"; umask 077; trap 'rm -rf "$work"' EXIT

if docker exec "$container" ntfy user list 2>/dev/null | grep -q '^user cockpit-radio '; then
  echo "user cockpit-radio exists"
else
  head -c 24 /dev/urandom | base64 | tr -d '/+=\n' > "$work/pw"
  docker exec -i "$container" sh -c 'read -r p; NTFY_PASSWORD="$p" ntfy user add --role=user cockpit-radio' < "$work/pw" >/dev/null
  echo "created user cockpit-radio"
fi
docker exec "$container" ntfy access cockpit-radio 'up*' write-only >/dev/null
echo "access: $(docker exec "$container" ntfy access cockpit-radio | tr '\n' ' ')"

docker exec "$container" ntfy token add --label "cockpit radio publish $(date +%F)" cockpit-radio 2>&1 \
  | grep -o 'tk_[A-Za-z0-9]*' | head -1 > "$work/token"
[ -s "$work/token" ] || { echo "no token came back" >&2; exit 1; }
"$HOME/.local/share/bjs-secret/venv/bin/python" "$here/store-key-in-bws.py" NTFY_COCKPIT_RADIO_TOKEN "$work/token" \
  "Token for the cockpit plugin to publish pushes to ntfy.burooj.dev: write-only on up* topics (user cockpit-radio). Created by plugin/provision-ntfy.sh."
export PATH="$HOME/.local/bin:$PATH"
id="$(bjs-bws secret list "$("$here/../tools/local-config.sh" bws.infrastructureProjectId)" | python3 -c 'import json,sys; print(next(s["id"] for s in json.load(sys.stdin) if s["key"]=="NTFY_COCKPIT_RADIO_TOKEN"))')"
echo "NTFY_COCKPIT_RADIO_TOKEN is secret id $id"
