#!/usr/bin/env bash
# Put Radio's speech models on the phone so the first call downloads nothing (T-211).
#   flock -o -w 3600 /home/admin/.cache/cockpit-radio/phone.lock bash push-models.sh MODELS_DIR
# Never wakes or unlocks the phone; changes no setting; plays nothing. Stops, changing nothing,
# unless the phone is locked and no call is running.
set -uo pipefail
src=${1:?models dir}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
pkg=dev.burooj.cockpitradio
stage=/data/local/tmp/radio-models
adb=(adb -s "$serial")
step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }
runas() { "${adb[@]}" shell run-as "$pkg" sh -c "'$1'"; }

step "phone state"
"${adb[@]}" get-state || exit 1
state=$(locked); echo "$state"
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
[[ $state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }
"${adb[@]}" shell dumpsys package "$pkg" | grep -E 'versionName|lastUpdateTime' | head -2
if "${adb[@]}" shell dumpsys activity services "$pkg" | grep -q 'CallService'; then
  echo "a call is running: stopping without touching it"; exit 5
fi
"${adb[@]}" shell df -h /data | tail -1

step "Radio's private files before"
runas 'ls -la files; du -sk files/models 2>/dev/null; ls -la files/models 2>/dev/null'

step "stage the models in $stage"
"${adb[@]}" shell rm -rf "$stage"
"${adb[@]}" push "$src" "$stage" | tail -1 || exit 1
"${adb[@]}" shell chmod -R a+rX "$stage"

step "copy into Radio's private files and swap in (the app is stopped first; it is not running a call)"
"${adb[@]}" shell am force-stop "$pkg"
if ! runas "rm -rf files/models.new && mkdir -p files/models.new && cp -R $stage/. files/models.new/"; then
  echo "run-as cp from $stage failed; streaming each file through run-as instead"
  runas 'rm -rf files/models.new && mkdir -p files/models.new/voices'
  (cd "$src" && find . -type f -printf '%P\n') | while IFS= read -r f; do
    "${adb[@]}" shell "run-as $pkg sh -c 'cat > files/models.new/$f'" < "$src/$f" || { echo "failed on $f"; exit 1; }
  done || exit 1
fi
runas 'rm -rf files/models.old; if [ -d files/models ]; then mv files/models files/models.old; fi; mv files/models.new files/models && rm -rf files/models.old'
# cp from the world-readable staging copy leaves files 0666; make them owner-only again.
runas 'find files/models -type d -exec chmod 700 {} + ; find files/models -type f -exec chmod 600 {} +'

step "verify: every file and size against bjslab's copy"
want=$(cd "$src" && find . -type f -printf '%s %P\n' | sort -k2)
have=$(runas 'cd files/models && find . -type f | while read f; do echo "$(stat -c %s "$f") ${f#./}"; done' | tr -d '\r' | sort -k2)
if [[ "$want" == "$have" ]]; then echo "all $(echo "$want" | wc -l) files match"; else
  echo "MISMATCH"; diff <(echo "$want") <(echo "$have"); fi
runas 'du -sk files/models; cat files/models/version.txt; echo; cat files/models/model-set.txt; echo; cat files/models/kokoro-revision.txt; echo; ls -la files/models files/models/voices'

step "remove the staging copy"
"${adb[@]}" shell rm -rf "$stage"
"${adb[@]}" shell ls "$stage" 2>&1 | head -1

step "phone left locked, screen as it was"
locked
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
