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

# Read the list first, on its own line, so a crash in sync-routes.py stops the script (set -e). Inside the
# `for ... in $(...)` it would leave an empty list, run the loop zero times and report success, and the
# doubled tool lines would come back with nothing saying why (T-246).
profiles="$("$python" "$here/sync-routes.py" --profiles "$hermes_home/config.yaml")"

failed=0
for profile in $profiles; do
  # A route can name a profile that has no folder (deleted, or not made yet). Say so and go on: one missing
  # profile must not skip the rest, or install's core-checkout check after this (T-246).
  if [ ! -d "$hermes_home/profiles/$profile" ]; then
    echo "profile-display: a cockpit route names profile '$profile', which has no folder under $hermes_home/profiles; skipped" >&2
    continue
  fi
  if [ "${1:-}" = "--remove" ]; then
    # Only the key install added. A user's own display.platforms.cockpit.* settings stay (T-246).
    # Only "the key isn't set" is fine; a real failure is reported and fails the script (T-246).
    "$here/unset-config-key.sh" display.platforms.cockpit.tool_progress "$profile" || failed=1
  elif ! hermes -p "$profile" config set display.platforms.cockpit.tool_progress off; then
    echo "profile-display: could not set tool_progress for profile '$profile'" >&2
    failed=1
  fi
done
exit "$failed"
