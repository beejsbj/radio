#!/usr/bin/env bash
# Route each served bot profile's Radio chat to that profile (gateway.profile_routes).
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/sync-routes.sh
#
# Hermes Agent's session authority runs a message in a non-default profile only when a profile
# route (or its own /p/<profile>/ listener) says so, so a new bot needs a route before Radio can
# send to it; until then the plugin answers 503 bot_not_routed. Re-run after adding a profile.
# Other platforms' routes are kept. Undo: plugin/uninstall.sh (or remove the cockpit-* entries by hand).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
hermes_home="${HERMES_HOME:-$HOME/.hermes}"
core="$hermes_home/hermes-agent"
routes="$(PYTHONPATH="$core" "$core/venv/bin/python" "$here/sync-routes.py" "$hermes_home/config.yaml")"
hermes config set gateway.profile_routes "$routes"
