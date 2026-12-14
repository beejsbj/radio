#!/usr/bin/env bash
# Print one of this machine's private settings (T-274): the values that must not be in the repository,
# such as bjslab's tailnet address, the phone's ADB name and Bitwarden secret ids.
#
#   tools/local-config.sh KEY            e.g. tools/local-config.sh cockpit.backendUrl
#
# They live in ${COCKPIT_RADIO_CONFIG:-~/.cockpit-radio/local.properties}, one `key=value` per line,
# `#` for comments, never committed. docs/dev.md ("Machine-local settings") lists the keys and how to
# fill the file. A missing file, key or value fails with exit 1, naming both, so no script quietly
# runs against a blank address. The app's Gradle build reads the same file.
set -euo pipefail
key="${1:-}"
[ -n "$key" ] || { echo "usage: tools/local-config.sh KEY" >&2; exit 2; }
file="${COCKPIT_RADIO_CONFIG:-$HOME/.cockpit-radio/local.properties}"
[ -r "$file" ] || { echo "No machine-local settings at $file, so no '$key'. See docs/dev.md, \"Machine-local settings\"." >&2; exit 1; }
value="$(awk -v k="$key" '
  /^[[:space:]]*#/ { next }
  { i = index($0, "="); if (i == 0) next
    name = substr($0, 1, i - 1); gsub(/^[[:space:]]+|[[:space:]]+$/, "", name)
    if (name != k) next
    v = substr($0, i + 1); gsub(/^[[:space:]]+|[[:space:]]+$/, "", v); found = v }
  END { printf "%s", found }' "$file")"
[ -n "$value" ] || { echo "'$key' is not set in $file. See docs/dev.md, \"Machine-local settings\"." >&2; exit 1; }
printf '%s\n' "$value"
