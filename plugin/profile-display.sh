#!/usr/bin/env bash
# Turn Hermes Agent's tool-progress messages off for the cockpit platform in each bot profile a
# cockpit route reaches, or with --remove, drop that setting again (T-222).
#
#   plugin/profile-display.sh            # from plugin/install.sh, after plugin/sync-routes.sh
#   plugin/profile-display.sh --remove   # from plugin/uninstall.sh, before the routes go
#
# Radio draws its own "working" line for each tool, so the gateway's tool-progress messages would
# show every tool twice. A turn routed to a bot's profile reads that profile's config.yaml, and
# Hermes Agent doesn't find the plugin's own display defaults from there (its platform registry
# looks only in the current profile's scope), so each routed profile says it itself. Only
# display.platforms.cockpit is written, through `hermes -p <profile> config`; Telegram and every
# other platform keep their own display settings.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
hermes_home="${HERMES_HOME:-$HOME/.hermes}"
python="${COCKPIT_PYTHON:-$hermes_home/hermes-agent/venv/bin/python}"

for profile in $("$python" "$here/sync-routes.py" --profiles "$hermes_home/config.yaml"); do
  if [ "${1:-}" = "--remove" ]; then
    hermes -p "$profile" config unset display.platforms.cockpit || true
  else
    hermes -p "$profile" config set display.platforms.cockpit.tool_progress off
  fi
done
