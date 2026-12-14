#!/usr/bin/env bash
# Undo plugin/install.sh: disable the plugin and its platform, remove the cockpit-* profile routes
# from gateway.profile_routes (other platforms' routes are kept), drop the cockpit display settings
# from the root config and from each profile those routes reached (only the keys install.sh wrote), and remove the plugin's files.
# Device keys in ~/.hermes/plugin-data/cockpit are kept (revoke them with python3 -m cockpit.keys).
# The root config is copied to config.yaml.bak-<time>-cockpit-uninstall before it is changed.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/uninstall.sh
# then plugin/restart-gateway.sh <ticket> "unload cockpit plugin".
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
hermes_home="${HERMES_HOME:-$HOME/.hermes}"
python="${COCKPIT_PYTHON:-$hermes_home/hermes-agent/venv/bin/python}"
config="$hermes_home/config.yaml"

cp -p "$config" "$config.bak-$(date -u +%Y%m%d-%H%M%S)-cockpit-uninstall"
hermes config set platforms.cockpit.enabled false
hermes plugins disable cockpit || true
# Only the two keys install.sh wrote, so a display.platforms.cockpit setting made by hand survives (T-246).
# "The key isn't set" is fine; any other failure stops the uninstall with a message (T-246).
"$here/unset-config-key.sh" display.platforms.cockpit.tool_progress
"$here/unset-config-key.sh" display.platforms.cockpit.live_status
COCKPIT_PYTHON="$python" "$here/profile-display.sh" --remove  # before the routes it reads go
routes="$("$python" "$here/sync-routes.py" --remove "$config")"
hermes config set gateway.profile_routes "$routes"
rm -rf "$hermes_home/plugins/cockpit"
echo "cockpit plugin disabled and removed, and its profile routes dropped; the disabled platforms.cockpit block stays in config.yaml (harmless)."
