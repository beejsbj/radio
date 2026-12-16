#!/usr/bin/env bash
# T-219 criterion 2 (device half): time from each cue's event to its cue starting, on the S23+,
# measured from the app's own timestamps in logcat, with media volume at 0.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/cue-latency-proof.sh APK OUTDIR [RUNS]
#
# Run on bjslab under the phone lock, as one script so no other worker interleaves. It never wakes
# or unlocks the phone, and stops (changing nothing) unless the phone is locked and the speech
# models are already in Radio's files. It installs the DEBUG build APK, starts a call by intent,
# fires each cue's event RUNS times (default 10) with the debug intent, and reads the app's
# `cue_played` and `cue_presented` log lines. It then proves the cues switch (off: nothing plays)
# and the re-render on a voice change, copies the rendered cue files out, restores the settings,
# and ends the call. Nothing is audible: the media volume is 0 and the numbers come from the app.
set -uo pipefail

apk=${1:?usage: cue-latency-proof.sh APK OUTDIR [RUNS]}
out=${2:?usage: cue-latency-proof.sh APK OUTDIR [RUNS]}
runs=${3:-10}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
service=$package/.calling.CallService
adb=(adb -s "$serial")
mkdir -p "$out"

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }
svc() { "${adb[@]}" shell am start-foreground-service -n "$service" -a "dev.burooj.cockpitradio.action.$1" "${@:2}" >/dev/null; }
fire() { svc DEBUG_CUE --es event "$1" --es to rose --es toname Rose; }
setting() { svc DEBUG_SETTING "$@"; }
count() { "${adb[@]}" logcat -d -s RadioCue:I | grep -c "$1"; }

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

step "speech models present?"
"${adb[@]}" shell run-as $package ls files/models 2>&1 | head -3

step "install the debug build"
"${adb[@]}" install -r "$apk"
"${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName

# Wait until a RadioCues "rendered N cues (voice=...)" line shows up, or the cache already has them.
wait_rendered() { # SECONDS
  for i in $(seq 1 $(( $1 / 2 ))); do
    sleep 2
    "${adb[@]}" logcat -d -s RadioCues:I | grep -q 'rendered' && return 0
  done
  return 1
}

step "the cues switch as the phone has it (read after the app's own one-time reset, to put back at the end)"
setting --es cue_voice default
sleep 3
cues_before=$("${adb[@]}" shell run-as $package grep -o "'name=\"cues_enabled\" value=\"[a-z]*\"'" shared_prefs/radio_settings.xml 2>/dev/null \
  | sed 's/.*value="\([a-z]*\)".*/\1/' | tail -1)
cues_before=${cues_before:-false}
echo "cues_enabled before: $cues_before"

step "settings: default voice, cues on, the bots to have switching cues for"
setting --es cue_voice default --ez cues true --es bots otto:Otto,rose:Rose
sleep 2

step "start a call with Otto"
"${adb[@]}" logcat -c
svc START_CALL --es bot otto --es name Otto
sleep 20   # the voice front loads; cues are loaded from files, and any missing one is rendered
wait_rendered 60 || echo "(nothing rendered: the cache already had every cue)"
sleep 5
"${adb[@]}" logcat -d -s RadioCues:I | tail -5 | cut -c1-220
"${adb[@]}" shell run-as $package ls -l files/cues

step "warm-up: one of each event, not counted"
for e in heard_you working done switching needs_yes_or_no switched_to_direct no_signal; do fire $e; sleep 3; done
"${adb[@]}" logcat -c

step "measure: $runs runs of each event"
for r in $(seq 1 "$runs"); do
  for e in heard_you working done switching needs_yes_or_no switched_to_direct no_signal; do
    fire $e
    sleep 2.6
  done
done
sleep 1
"${adb[@]}" logcat -d -v threadtime -s RadioCue:I RadioCues:I RadioCall:I > "$out/cue-latency-logcat.txt"
grep -c cue_played "$out/cue-latency-logcat.txt" | sed 's/^/cue_played lines: /'

step "the cues switch: off, then fire every event"
"${adb[@]}" logcat -c
setting --ez cues false
sleep 1
for e in heard_you working done switching needs_yes_or_no switched_to_direct no_signal; do fire $e; sleep 1.5; done
sleep 1
"${adb[@]}" logcat -d -v threadtime -s RadioCue:I RadioCall:I RadioCallService:I > "$out/cues-off-logcat.txt"
echo "cue_played while off: $(grep -c cue_played "$out/cues-off-logcat.txt")"
setting --ez cues true
sleep 1
"${adb[@]}" logcat -c
fire heard_you; sleep 2
echo "cue_played after switching back on: $(count cue_played)"

step "a voice change re-renders (ff_siwis, then back to the default)"
"${adb[@]}" logcat -c
setting --es cue_voice ff_siwis
wait_rendered 180 || echo "NOT re-rendered within 180 s"
sleep 3
"${adb[@]}" logcat -d -v threadtime -s RadioCues:I RadioCallService:I > "$out/voice-change-logcat.txt"
cut -c1-220 "$out/voice-change-logcat.txt"
"${adb[@]}" shell run-as $package ls -l files/cues | tee "$out/cues-after-voice-change.txt"
"${adb[@]}" logcat -c
setting --es cue_voice default
wait_rendered 180 || echo "NOT re-rendered within 180 s"
sleep 3
"${adb[@]}" logcat -d -v threadtime -s RadioCues:I RadioCallService:I > "$out/voice-restored-logcat.txt"
cut -c1-220 "$out/voice-restored-logcat.txt"

step "copy the rendered cue files out"
mkdir -p "$out/cues"
for f in $("${adb[@]}" shell run-as $package ls files/cues | tr -d '\r'); do
  "${adb[@]}" exec-out run-as $package cat "files/cues/$f" > "$out/cues/$f"
done
ls -l "$out/cues"

step "put the cues switch back as it was ($cues_before)"
setting --ez cues "$cues_before"
sleep 2

step "end the call"
svc END_CALL
sleep 3
"${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground' || echo "(no services: call ended)"
echo "phone left locked: $(locked)"
echo "media volume: $("${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*')"
