#!/usr/bin/env bash
# Install the cockpit plugin from this checkout into Hermes Agent on bjslab.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/install.sh
#
# It copies plugin/cockpit into ~/.hermes/plugins/cockpit (outside Hermes Agent's core), records
# the commit it came from, enables the plugin, and writes the platform block to the root
# config.yaml (listen on the tailnet address only, publish pushes to Burooj's ntfy server) and one profile route per served bot. It does not restart the gateway: run
# plugin/restart-gateway.sh for that. It refuses to run if Hermes Agent's core checkout is dirty,
# and checks again afterwards.
#
# Undo: plugin/uninstall.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/.." && pwd)"
hermes_home="${HERMES_HOME:-$HOME/.hermes}"
core="$hermes_home/hermes-agent"
dest="$hermes_home/plugins/cockpit"
# T-274: bjslab's tailnet address and the Bitwarden id are machine-local settings (tools/local-config.sh); the
# plugin listens on the host of cockpit.backendUrl, the same address the app builds against.
host="${COCKPIT_HOST:-$(python3 -I -c 'import sys, urllib.parse; print(urllib.parse.urlsplit(sys.argv[1]).hostname or "")' "$("$repo/tools/local-config.sh" cockpit.backendUrl)")}"
[ -n "$host" ] || { echo "cockpit.backendUrl has no host; see docs/dev.md, \"Machine-local settings\"." >&2; exit 1; }
port="${COCKPIT_PORT:-8643}"
# Pushes (T-221): Burooj's own ntfy server, and the id (not the value) of the Bitwarden secret holding the
# write-only token plugin/provision-ntfy.sh made. The plugin reads the token from Bitwarden when it needs it.
ntfy_base="${COCKPIT_NTFY_BASE_URL:-https://ntfy.burooj.dev}"
ntfy_secret_id="${COCKPIT_NTFY_TOKEN_SECRET_ID:-$("$repo/tools/local-config.sh" bws.ntfyTokenSecretId)}"

core_dirty() { git -C "$core" status --short; }
if [ -n "$(core_dirty)" ]; then
  echo "Hermes Agent's core checkout has local changes; refusing to install." >&2
  exit 1
fi
if [ -n "$(git -C "$repo" status --short -- plugin/cockpit)" ]; then
  echo "plugin/cockpit has uncommitted changes; commit first so the install names a commit." >&2
  exit 1
fi
commit="$(git -C "$repo" rev-parse HEAD)"

mkdir -p "$dest"
# INSTALLED_FROM is excluded, so --delete leaves it as it was: it is written last (T-319), once every step
# below has succeeded. The deploy checks and the undo runbook read it as proof of a good install.
rsync -a --delete --exclude tests --exclude __pycache__ --exclude '*.pyc' --exclude INSTALLED_FROM \
  "$repo/plugin/cockpit/" "$dest/"
# T-257: the plugin's data (conversations, device keys, attachments, feedback, the published app) is for the
# gateway's user alone. Existing folders go to 700 and files to 600; nothing else about them changes. Here,
# the moment the new code is in place and before any step below that can stop the install. A failure is
# said at once, with the re-run hint, and the later steps still run; the exit status is returned at the end.
tighten_status=0
"$here/tighten-data.sh" "$hermes_home/plugin-data/cockpit" || {
  tighten_status=$?
  echo "the plugin is being installed, but plugin/tighten-data.sh could not make everything private (see above). Fix that and run plugin/install.sh again: it is the only thing that updates INSTALLED_FROM. (plugin/tighten-data.sh $hermes_home/plugin-data/cockpit alone tightens the data but does not.)" >&2
}

hermes plugins enable cockpit --no-allow-tool-override
hermes config set platforms.cockpit.enabled true
hermes config set platforms.cockpit.extra.host "$host"
hermes config set platforms.cockpit.extra.port "$port"
# Radio draws its own "working" line from the gateway's live status (T-222), so the gateway's tool
# progress messages would say the same thing twice. Off for this platform only; every other platform
# keeps the global display.tool_progress. This covers the default profile's turns.
hermes config set display.platforms.cockpit.tool_progress off
hermes config set display.platforms.cockpit.live_status full
hermes config set platforms.cockpit.extra.ntfy_base_url "$ntfy_base"
hermes config set platforms.cockpit.extra.ntfy_token_secret_id "$ntfy_secret_id"
"$here/sync-routes.sh"
# The same for each bot profile a cockpit route reaches: their turns read their own config. A failure here
# is reported after the core-checkout check below, not before it, so that check always runs (T-246).
display_status=0
"$here/profile-display.sh" || display_status=$?

if [ -n "$(core_dirty)" ]; then
  echo "Hermes Agent's core checkout changed during install: investigate before restarting." >&2
  exit 1
fi
if [ "$display_status" -ne 0 ]; then
  echo "the plugin files are copied, but plugin/profile-display.sh failed (see above): Radio's tool lines may show twice in some bot profiles. Fix it and run plugin/install.sh again: it is the only thing that updates INSTALLED_FROM (plugin/profile-display.sh alone does not)." >&2
fi
if [ "$display_status" -ne 0 ] || [ "$tighten_status" -ne 0 ]; then
  exit $((display_status != 0 ? display_status : tighten_status))
fi
printf '%s\n' "$commit" > "$dest/INSTALLED_FROM"
echo "installed cockpit plugin from $commit into $dest (listen $host:$port); restart the gateway to load it"
