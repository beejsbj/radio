#!/usr/bin/env bash
# Install the cockpit plugin from this checkout into Hermes Agent on bjslab.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/install.sh
#
# It copies plugin/cockpit into ~/.hermes/plugins/cockpit (outside Hermes Agent's core), records
# the commit it came from, enables the plugin, and writes the platform block to the root
# config.yaml (listen on the tailnet address only) and one profile route per served bot. It does not restart the gateway: run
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
host="${COCKPIT_HOST:-<bjslab tailnet address>}"
port="${COCKPIT_PORT:-8643}"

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
rsync -a --delete --exclude tests --exclude __pycache__ --exclude '*.pyc' \
  "$repo/plugin/cockpit/" "$dest/"
printf '%s\n' "$commit" > "$dest/INSTALLED_FROM"

hermes plugins enable cockpit --no-allow-tool-override
hermes config set platforms.cockpit.enabled true
hermes config set platforms.cockpit.extra.host "$host"
hermes config set platforms.cockpit.extra.port "$port"
"$here/sync-routes.sh"

if [ -n "$(core_dirty)" ]; then
  echo "Hermes Agent's core checkout changed during install: investigate before restarting." >&2
  exit 1
fi
echo "installed cockpit plugin from $commit into $dest (listen $host:$port); restart the gateway to load it"
