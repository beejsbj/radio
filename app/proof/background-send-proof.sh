#!/usr/bin/env bash
# T-228 on the phone: with Radio closed and the phone locked, a queued message is delivered by the
# background worker, and the plugin's history shows it exactly once.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/background-send-proof.sh APK
#
# Run it on bjslab under the phone lock, as one script. It never wakes or unlocks the phone and
# keeps media volume at 0. It stops, changing nothing, when the phone is not locked. The message is
# a harmless line to Otto: "test from Radio's background sender, no reply needed".
set -uo pipefail

apk=${1:?usage: background-send-proof.sh APK}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
adb=(adb -s "$serial")
here="$(cd "$(dirname "$0")/.." && pwd)"
repo="$(cd "$here/.." && pwd)"

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }

step "phone state"
"${adb[@]}" get-state || exit 1
lock_state=$(locked); echo "$lock_state"
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
[[ $lock_state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }

step "media volume to 0"
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0 >/dev/null 2>&1
volume=$("${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*')
echo "$volume"
[[ $volume == "volume is 0" ]] || { echo "media volume is not 0; stopping"; exit 1; }

step "install (data kept), then make sure Radio is closed"
# An APK signed with another key cannot replace Radio (INSTALL_FAILED_UPDATE_INCOMPATIBLE): build it on
# bjslab, whose debug key signed the installed one, and stop here if the install fails (T-238 F5a).
"${adb[@]}" install -r "$apk" || { echo "install failed: stopping (is the APK signed with bjslab's debug key?)"; exit 1; }
"${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName
"${adb[@]}" shell am force-stop "$package"
"${adb[@]}" shell pidof "$package" || echo "(Radio is not running)"

id="c_proof$(date +%s)"
text="test from Radio's background sender, no reply needed"
step "queue one message to Otto with the screen off and Radio closed (id $id)"
"${adb[@]}" logcat -c
# force-stop leaves the package stopped, and broadcasts skip stopped packages unless told not to (T-238 F5b).
"${adb[@]}" shell am broadcast --include-stopped-packages -n "$package/.DebugQueueReceiver" -a dev.burooj.cockpitradio.action.QUEUE \
  --es bot otto --es id "$id" --es text "\"$text\""

step "wait for the worker to deliver it"
delivered=no
for _ in $(seq 1 60); do
  if "${adb[@]}" logcat -d -s CockpitRadioOutbox:I | grep -q "Delivered the queue"; then delivered=yes; break; fi
  sleep 2
done
echo "delivered by the worker: $delivered"
if [[ $delivered == no ]]; then
  # In Doze the system may simply not have run the job yet: show its state, so a deferral can be told from a failure (T-238 F5c).
  step "not delivered in 120 s: what the job scheduler says about Radio's jobs"
  "${adb[@]}" shell "dumpsys jobscheduler $package | grep $package" | head -30
fi

step "PROOF: logcat (Radio's own lines)"
"${adb[@]}" logcat -d -s CockpitRadioDebug:I CockpitRadioOutbox:I
step "PROOF: phone still locked, Radio's process has no activity"
locked
"${adb[@]}" shell "dumpsys activity activities | grep -c dev.burooj.cockpitradio/.MainActivity" | tr -d '\r' | sed 's/^/MainActivity records: /'

step "PROOF: the plugin's history route has it once"
"$repo/plugin/proof/history-check.sh" otto "$id"
status=$?
step "done (history check exit $status; worker delivered: $delivered)"
[[ $delivered == yes && $status == 0 ]]
