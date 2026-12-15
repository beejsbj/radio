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
check "radio_log: Radio's own crash, whole (the FATAL line held for its Process line)" 3 "$(grep -c 'AndroidRuntime( 2345)' <<<"$out")"
check "radio_log: every line that left the phone is Radio's (allowlist)" 0 "$(stand_in_foreign "$STAND_IN_EGRESS" | wc -l | tr -d ' ')"
check "radio_log: Radio's crash in a pid another app later reused comes back" 1 "$(grep -c "radio's second crash" <<<"$out")"
check "radio_log: the reused pid's later crash stays on the phone" 0 "$(grep -c 'messenger crash in a reused pid' "$STAND_IN_EGRESS")"
check "radio_log: a crash whose text names Radio's Process line stays on the phone" 0 "$(grep -c 'sibling reported' "$STAND_IN_EGRESS")"

# Every proof script (PR #50 rounds 1 and 2): whatever a script reads off the phone is filtered there. A line that runs
# dumpsys or logcat through adb passes only in one of these shapes, and a new script that reads any other way fails here:
#   - logcat -c (clears, reads nothing);
#   - logcat with -s and Radio's tags, and no AndroidRuntime and no "*:" (every app's lines); radio_log reads crashes;
#   - dumpsys package, activity services or activity processes, for "$package" or "$pkg" only;
#   - a quoted on-phone command, shell "dumpsys ... | grep ..." (or a case), whose filter runs on the phone.
# What it can't see: a command built in a variable first (shell "$cmd"). No proof script does that today.
unfiltered_reads() {
  local hit l
  grep -nHE 'dumpsys|logcat' "$@" | grep -vE '^[^:]+:[0-9]+:[[:space:]]*#' | while IFS= read -r hit; do
    l=${hit#*:}; l=${l#*:}
    if [[ $l =~ (\}\"|shell|exec-out)\ +[\"\']?logcat ]]; then
      [[ $l =~ logcat\ -c ]] && continue
      [[ $l =~ logcat\ [^|]*-s\  && ! $l =~ AndroidRuntime && ! $l =~ \*: ]] && continue
      echo "$hit"
    elif [[ $l =~ (shell|exec-out)\ +[\"\'][^\"\']*dumpsys ]]; then
      [[ $l =~ (shell|exec-out)\ +[\"\'][^\"\']*dumpsys[^\"\']*(\||case\ ) ]] && continue
      echo "$hit"
    elif [[ $l =~ (shell|exec-out)\ +dumpsys ]]; then
      [[ $l =~ (shell|exec-out)\ +dumpsys\ (package|activity\ services|activity\ processes)\ \"\$\{?(package|pkg)\}?\" ]] && continue
      echo "$hit"
    fi
  done
}
# The guard itself, on lines that must fail it (Opus's mutation C, and one per item-4 dump) and lines that must pass.
mkdir -p "$work/guard"
cat >"$work/guard/bad.sh" <<'BAD'
"${adb[@]}" shell "logcat -d -v time" | grep -E "Radio|AndroidRuntime"
"${adb[@]}" logcat -d -v time "*:W"
"${adb[@]}" logcat -d -s "*:W"
"${adb[@]}" logcat -d -v time -s RadioCall AndroidRuntime
"${adb[@]}" shell dumpsys window | grep isKeyguardShowing
"${adb[@]}" shell dumpsys power | grep mWakefulness
"${adb[@]}" shell dumpsys connectivity | grep -c WIFI
"${adb[@]}" shell dumpsys activity activities | grep topResumedActivity
"${adb[@]}" shell dumpsys jobscheduler "$package" | grep -A3 "$package"
"${adb[@]}" shell dumpsys thermalservice | grep Status
"${adb[@]}" shell dumpsys battery | grep level
"${adb[@]}" shell "dumpsys battery"
"${adb[@]}" exec-out dumpsys audio
"${adb[@]}" shell dumpsys package | grep "$package"
BAD
cat >"$work/guard/good.sh" <<'GOOD'
"${adb[@]}" logcat -c
"${adb[@]}" logcat -d -v time -s RadioTurnProof
"${adb[@]}" shell "dumpsys window | grep -E 'isKeyguardShowing'" | tr -d '\r'
"${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName
"${adb[@]}" shell dumpsys activity services "$pkg" | grep -q CallService
"${adb[@]}" shell "d=\$(dumpsys audio) || exit 0; case \"\$d\" in *Radio*) echo yes ;; esac"
# "${adb[@]}" shell dumpsys window   (a comment)
step "PROOF: dumpsys activity services while locked"
GOOD
check "guard: every unfiltered read fails it" 14 "$(unfiltered_reads "$work/guard/bad.sh" | wc -l | tr -d ' ')"
check "guard: the filtered shapes pass it" "" "$(unfiltered_reads "$work/guard/good.sh")"

if scripts=$(cd "$here/../.." && git ls-files 'app/proof/*.sh' 'docs/proof/*.sh' 'tools/*.sh' 2>/dev/null) && [ -n "$scripts" ]; then
  scripts=$(grep -v -e '/test-' -e 'stand-in-phone.sh' -e '/phone-checks.sh' -e '/fake-' <<<"$scripts")
  check "guard: found the proof scripts" yes "$([ "$(wc -l <<<"$scripts")" -ge 10 ] && echo yes || echo no)"
  # shellcheck disable=SC2086  # one word per script path
  check "no proof script reads the phone unfiltered (other apps' lines or dumps on bjslab)" "" "$(cd "$here/../.." && unfiltered_reads $scripts)"
else
  check "guard: found the proof scripts (needs a git checkout)" "a list of scripts" "nothing"
fi

if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
