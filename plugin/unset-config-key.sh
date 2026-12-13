#!/usr/bin/env bash
# `hermes config unset KEY` for one key, in one bot profile or the root config, treating only "the key isn't
# set" as success (T-246). Hermes Agent fails that way when there is nothing to remove, which is not a problem
# for an uninstall; anything else (hermes missing from PATH, an unreadable or broken config) is a real failure
# that must not look like success, so it is said on stderr and the exit is 1.
#
#   plugin/unset-config-key.sh KEY [PROFILE]
set -uo pipefail
key="${1:?usage: unset-config-key.sh KEY [PROFILE]}"
profile="${2:-}"
if [ -n "$profile" ]; then
  args=(-p "$profile" config unset "$key")
else
  args=(config unset "$key")
fi
if out="$(hermes "${args[@]}" 2>&1)"; then
  exit 0
fi
case "$out" in
  *"Config key not set"*) exit 0 ;;
esac
echo "unset-config-key: 'hermes ${args[*]}' failed: $out" >&2
exit 1
