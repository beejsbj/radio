#!/usr/bin/env bash
# T-211 criterion 3, the half an agent can run: with the phone locked, start a call with an `am`
# intent and show Radio's foreground service running, then end the call.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/call-locked-proof.sh APK [HOLD_SECONDS]
#
# Run it on bjslab under the phone lock, as one script so no other worker interleaves. It never
# wakes or unlocks the phone, and keeps media volume at 0 before anything starts. Nothing plays:
# a call speaks only after a turn, and this script sends none. HOLD_SECONDS (default 45) keeps the
# call open that long so the first model download can be seen starting.
#
# It stops, changing nothing, when the phone is not locked (someone may be using it) or is not
# on Wi-Fi (a first call without the models downloads about 330 MB of them).
set -uo pipefail

apk=${1:?usage: call-locked-proof.sh APK [HOLD_SECONDS]}
hold=${2:-45}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
service=$package/.calling.CallService
adb=(adb -s "$serial")
# shellcheck source=private-files.sh
source "$(dirname "${BASH_SOURCE[0]}")/private-files.sh"
# shellcheck source=phone-checks.sh
source "$(dirname "${BASH_SOURCE[0]}")/phone-checks.sh"

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }

step "phone state"
"${adb[@]}" get-state || exit 1
lock_state=$(locked)
echo "$lock_state"
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
[[ $lock_state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }
wifi=$("${adb[@]}" shell "dumpsys connectivity | grep -c 'NetworkAgentInfo.*WIFI.*CONNECTED'" | tr -d '\r')
echo "Wi-Fi networks connected: $wifi"
[[ $wifi -ge 1 ]] || { echo "not on Wi-Fi: stopping before the model download"; exit 4; }

step "media volume to 0"
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0 >/dev/null 2>&1
volume=$("${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*')
echo "$volume"
[[ $volume == "volume is 0" ]] || { echo "media volume is not 0; stopping"; exit 1; }

step "install"
"${adb[@]}" install -r "$apk"
"${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName

step "no call running yet"
"${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground' || echo "(no services)"

step "start a call with Otto by intent"
"${adb[@]}" logcat -c
"${adb[@]}" shell am start-foreground-service -n "$service" \
  -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto
sleep 5

step "PROOF: dumpsys activity services while locked"
locked
"${adb[@]}" shell dumpsys activity services "$package" \
  | grep -E 'ServiceRecord|isForeground|foregroundId|foregroundServiceType|startForegroundCount|createTime' \
  || echo "(no services)"

step "holding the call ${hold}s; model download so far"
sleep "$hold"
locked
"${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground' || echo "(no services)"
private_files_summary
"${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*'

step "end the call"
"${adb[@]}" shell am start-foreground-service -n "$service" -a dev.burooj.cockpitradio.action.END_CALL
sleep 3
"${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground' || echo "(no services: call ended)"

step "Radio's log"
radio_log "$package" RadioCallService RadioCall RadioVoiceFront | grep -v -i 'key' | tail -40

step "no audio stored: Radio's private files"
check_no_audio_files || audio_failed=1

step "phone left locked, screen as it was"
locked
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1

if [ "${audio_failed:-0}" != 0 ]; then echo "PROOF FAILED: the no-audio check failed (see above)"; exit 1; fi
