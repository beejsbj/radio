#!/usr/bin/env bash
# Restart the Hermes gateway only when no run is active, and log the restart.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/restart-gateway.sh T-207 "load cockpit plugin"
#
# `hermes gateway restart` without --yes names live work (turns, cron jobs, background
# delegations) and refuses when there is no terminal to confirm on, so running it without a
# terminal restarts only an idle gateway. Every attempt is appended to the restart log.
set -uo pipefail
ticket="${1:?ticket id}"
reason="${2:?reason}"
log="${COCKPIT_RESTART_LOG:-/home/admin/.cache/cockpit-radio/gateway-restarts.log}"
out="$(hermes gateway restart </dev/null 2>&1)"
status=$?
if [ $status -eq 0 ] && systemctl --user is-active --quiet hermes-gateway.service; then
  result="restarted"
else
  result="not restarted (exit $status): $(printf '%s' "$out" | grep -v 'Command helper' | tail -1)"
fi
printf '%s\t%s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$ticket" "$reason" "$result" >> "$log"
printf '%s\n' "$out" | grep -v 'Command helper'
echo "logged: $result"
[ "$result" = "restarted" ]
