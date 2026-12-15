#!/usr/bin/env bash
# Tests for app/proof/phone-checks.sh (T-347 item 6): a speed proof stops when Battery Saver is on, or can't be read,
# unless BATTERY_SAVER_OK=yes says to run anyway. Also runs turn-latency-proof.sh against its stand-in adb.
# (The probe's and the bake-off's own tests cover their runs: test-locked-speech-probe.sh, test-bakeoff-locked-proof.sh.)
#
#   bash app/proof/test-phone-checks.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failed=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; failed=$((failed + 1)); fi; }

# The function on its own, against an adb that prints $LOW_POWER (CRs as a real adb shell adds them).
fake_adb() { [ "${LOW_POWER+set}" = set ] && printf '%s\r\n' "$LOW_POWER"; }
adb=(fake_adb)
# shellcheck source=app/proof/phone-checks.sh
source "$here/phone-checks.sh"
saver() { out=$(LOW_POWER="$1" BATTERY_SAVER_OK="${2:-}" check_battery_saver 2>&1); status=$?; }

saver 0;    check "off (0): goes on" 0 "$status"
saver null; check "never set (null): goes on" 0 "$status"
saver 1;    check "on (1): stops" 1 "$status"
case $out in *"Battery Saver is on"*"stopping"*) check "on: says why" ok ok ;; *) check "on: says why" "Battery Saver is on ... stopping" "$out" ;; esac
saver "";   check "unreadable (nothing printed): stops" 1 "$status"
saver "Exception: no such setting"; check "unreadable (an error): stops" 1 "$status"
saver 1 yes; check "on, BATTERY_SAVER_OK=yes: goes on" 0 "$status"
case $out in *"not comparable"*) check "on, BATTERY_SAVER_OK=yes: the log marks the timings" ok ok ;; *) check "on, BATTERY_SAVER_OK=yes: the log marks the timings" "not comparable" "$out" ;; esac
saver 1 1;  check "on, BATTERY_SAVER_OK=1 (not yes): stops" 1 "$status"

# turn-latency-proof.sh against its stand-in phone (locked, screen off, Wi-Fi): Battery Saver on stops it with exit 7,
# before it touches the volume or installs anything.
mkdir -p "$work/state" "$work/utt" "$work/kws"
touch "$work/app.apk"
out=$(PATH="$here/turn-latency/fake-adb:$PATH" FAKE_STATE="$work/state" FAKE_LOW_POWER=1 ANDROID_SERIAL=fake \
  bash "$here/turn-latency/turn-latency-proof.sh" "$work/app.apk" "$work/utt" "$work/kws" 2>&1)
check "turn latency, Battery Saver on: exit 7" 7 $?
check "turn latency, Battery Saver on: volume never set" 0 "$(grep -c 'volume --stream 3 --set' "$work/state/calls")"
check "turn latency, Battery Saver on: nothing installed" 0 "$(grep -c ' install ' "$work/state/calls")"
case $out in *"Battery Saver is on"*) check "turn latency, Battery Saver on: says why" ok ok ;; *) check "turn latency, Battery Saver on: says why" "Battery Saver is on" "$out" ;; esac

# radio_log (PR #50 round 1, Opus 2): Radio's tags and Radio's own crash come back; another app's crash, and a look-alike
# package's, stay on the phone. Against the stand-in phone, which records what it gives back.
# shellcheck source=app/proof/stand-in-phone.sh
source "$here/stand-in-phone.sh"
phone_adb() { [ "$1" = -s ] && shift 2; stand_in_phone "$@"; }
# shellcheck disable=SC2034  # read by radio_log
adb=(phone_adb -s fake)
export STAND_IN_EGRESS="$work/egress"; : >"$STAND_IN_EGRESS"
out=$(radio_log dev.burooj.cockpitradio RadioCall RadioBench)
check "radio_log: Radio's own lines" 2 "$(grep -c '/Radio' <<<"$out")"
check "radio_log: Radio's own crash, whole" 3 "$(grep -c 'AndroidRuntime( 2345)' <<<"$out")"
check "radio_log: nothing of another app left the phone" 0 "$(grep -c 'messenger\|look-alike\|cockpitradio\.other\|Messenger' "$STAND_IN_EGRESS")"

# Every proof script (PR #50 round 1): no read of every app's crashes, and no whole dump about other apps brought to
# bjslab to be filtered there. A new script that does either fails here.
scripts=$(cd "$here/../.." && git ls-files 'app/proof/*.sh' 'docs/proof/*.sh' | grep -v -e '/test-' -e 'stand-in-phone.sh' -e 'phone-checks.sh')
# shellcheck disable=SC2086  # one word per script path
offenders=$(cd "$here/../.." && grep -nE 'logcat[^|"]*AndroidRuntime|shell dumpsys (audio|deviceidle|activity oom)' $scripts)
check "no proof script reads other apps' crashes or dumps on bjslab" "" "$offenders"

if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
