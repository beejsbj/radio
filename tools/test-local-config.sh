#!/usr/bin/env bash
# Tests tools/local-config.sh (T-274): a setting comes from this machine's private file, and a missing
# file, key or value fails loudly, naming the key and the file.
#
#   tools/test-local-config.sh
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tool="$here/local-config.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fails=0
check() { # name, expected exit, expected stdout, stderr must contain ("" = anything), args...
  local name=$1 want_rc=$2 want_out=$3 want_err=$4; shift 4
  local out err rc
  out="$(bash "$tool" "$@" 2>"$work/err")"; rc=$?; err="$(cat "$work/err")"
  if [ "$rc" != "$want_rc" ] || [ "$out" != "$want_out" ] || { [ -n "$want_err" ] && [[ $err != *"$want_err"* ]]; }; then
    echo "FAIL: $name (exit $rc, out '$out', err '$err')"; fails=$((fails + 1))
  else
    echo "ok: $name"
  fi
}

cfg="$work/local.properties"
printf '# a comment\ncockpit.backendUrl = http://192.0.2.10:8643/cockpit/v0\nradio.adbSerial=adb-TEST-serial\nempty.key=\n' > "$cfg"
export COCKPIT_RADIO_CONFIG="$cfg"
check "reads a key, trimming spaces around =" 0 "http://192.0.2.10:8643/cockpit/v0" "" cockpit.backendUrl
check "reads a key with no spaces" 0 "adb-TEST-serial" "" radio.adbSerial
check "a missing key fails, naming key and file" 1 "" "bws.organizationId" bws.organizationId
check "the failure says which file" 1 "" "$cfg" bws.organizationId
check "an empty value fails" 1 "" "empty.key" empty.key
check "a key is matched whole, not as a prefix" 1 "" "cockpit.backend" cockpit.backend
check "no key is a usage error" 2 "" "usage"
export COCKPIT_RADIO_CONFIG="$work/missing.properties"
check "a missing file fails, naming the file" 1 "" "$work/missing.properties" cockpit.backendUrl
unset COCKPIT_RADIO_CONFIG
HOME="$work/home" check "the default file is ~/.cockpit-radio/local.properties" 1 "" "$work/home/.cockpit-radio/local.properties" cockpit.backendUrl

[ "$fails" = 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
