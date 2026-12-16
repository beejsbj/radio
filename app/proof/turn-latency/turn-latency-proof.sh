#!/usr/bin/env bash
# T-213 criterion 4, the half an agent can run: end-of-speech to end-of-turn latency on the S23+,
# measured through the real on-device pipeline (Silero VAD, Parakeet-EOU, Smart Turn v3.2, the
# keyword spotter and the call engine) with synthetic speech played in place of the microphone.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
#     app/proof/turn-latency/turn-latency-proof.sh APK UTTERANCES_DIR KWS_BUNDLE_DIR
#
# UTTERANCES_DIR is make_utterances.py's output (latency/ and keywords/); KWS_BUNDLE_DIR is
# app/models/kws/build-bundle.sh's. Runs on bjslab as one script under the phone lock. It never
# wakes or unlocks the phone, and nothing is spoken: proof calls never send a turn to a bot.
#
# Burooj's use comes first. The script starts only if the phone is locked with its screen off
# (wakefulness Asleep, or Dozing, as the S23+ reads when locked; Awake or Dreaming stop it) and
# on Wi-Fi (a first hands-free call downloads Smart Turn, 11.1 MB), and it checks the lock and the
# screen again every 10 s: if either changes, it stops. However it stops (done, refused, an adb
# failure, Ctrl-C, a dropped ssh), a trap ends the proof call, deletes the proof audio and puts
# media volume back to what it found. Volume is 0 while the proof runs.
set -uo pipefail

apk=${1:?usage: turn-latency-proof.sh APK UTTERANCES_DIR KWS_BUNDLE_DIR}
utterances=${2:?}
kws=${3:?}
here=$(cd "$(dirname "$0")" && pwd)
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
service=$package/.calling.CallService
adb=(adb -s "$serial")
# shellcheck source=app/proof/phone-checks.sh
source "$(dirname "$0")/../phone-checks.sh"
export ANDROID_SERIAL=$serial

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }
awake() { "${adb[@]}" shell "dumpsys power | grep -Eo 'mWakefulness=[A-Za-z]+'" | tr -d '\r' | head -1; }
volume() { "${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -Eo 'volume is [0-9]+' | grep -Eo '[0-9]+$'; }

# The screen is off: Asleep, or Dozing (the S23+'s locked state, with always-on display).
screen_off() { [[ $1 == "mWakefulness=Asleep" || $1 == "mWakefulness=Dozing" ]]; }

# Stop, through the trap, unless the phone is still locked with its screen off.
idle_or_stop() {
  local lock screen
  lock=$(locked)
  screen=$(awake)
  if [[ $lock != "isKeyguardShowing=true" ]] || ! screen_off "$screen"; then
    echo "phone in use or reachable no more ($lock, $screen): stopping"
    exit 6
  fi
}

call_started=false
audio_pushed=false
found_volume=""
cleanup() {
  local code=$?
  trap - EXIT INT TERM HUP
  step "cleanup (exit $code)"
  if $call_started; then
    "${adb[@]}" shell am start-foreground-service -n "$service" -a dev.burooj.cockpitradio.action.END_CALL >/dev/null 2>&1 \
      && echo "proof call ended" || echo "could not end the proof call over adb; it ends itself once its audio has played"
  fi
  if $audio_pushed; then
    # adb joins words with spaces for the phone's shell: the run-as script goes over as one quoted
    # string. The all-clear is printed only when the listing itself worked.
    local listing
    if listing=$("${adb[@]}" shell "run-as $package sh -c 'rm -rf files/turnproof_latency files/turnproof_keywords; find files -type f; [ ! -d cache ] || find cache -type f'"); then
      grep -Ei '\.(wav|pcm|mp3|m4a|ogg|opus|aac|amr|3gp)$' <<<"$listing" || echo "no audio files"
    else
      echo "could not delete or list the proof audio over adb: check files/turnproof_* by hand"
    fi
  fi
  if [[ -n $found_volume ]]; then
    "${adb[@]}" shell cmd media_session volume --stream 3 --set "$found_volume" >/dev/null 2>&1
    echo "media volume put back to $found_volume (now $(volume))"
  fi
  echo "$(locked) $(awake)"
  exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

step "phone state"
"${adb[@]}" get-state || exit 1
echo "$(locked) $(awake)"
lock_state=$(locked)
[[ $lock_state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }
screen_off "$(awake)" || { echo "phone's screen is on: stopping without touching it"; exit 3; }
check_battery_saver || exit 7
wifi=$("${adb[@]}" shell "dumpsys connectivity | grep -c 'NetworkAgentInfo.*WIFI.*CONNECTED'" | tr -d '\r')
echo "Wi-Fi networks connected: $wifi"
[[ $wifi -ge 1 ]] || { echo "not on Wi-Fi: stopping before any model download"; exit 4; }

step "media volume to 0"
found_volume=$(volume)
[[ -n $found_volume ]] || { echo "can't read media volume; stopping"; exit 1; }
echo "found media volume $found_volume; it goes back at the end"
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0 >/dev/null 2>&1
[[ $(volume) == 0 ]] || { echo "media volume is not 0; stopping"; exit 1; }

idle_or_stop
step "install"
"${adb[@]}" install -r "$apk" || exit 1
"${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName

idle_or_stop
step "keyword-spotting bundle and synthetic proof audio into Radio's private files"
"$here/../push-private-files.sh" "$kws" models_kws || exit 1
audio_pushed=true
"$here/../push-private-files.sh" "$utterances/latency" turnproof_latency >/dev/null || exit 1
"$here/../push-private-files.sh" "$utterances/keywords" turnproof_keywords >/dev/null || exit 1
"${adb[@]}" shell "run-as $package sh -c 'ls files; du -sk files/models_* 2>/dev/null'"

run_set() {
  local dir=$1 limit=$2
  idle_or_stop
  step "call with proof audio files/$dir (hands-free, dry run: nothing is sent to a bot)"
  "${adb[@]}" logcat -c
  call_started=true
  # proof_skip_own_voice (T-347): with Burooj enrolled, the own-voice gate hears the synthetic voice as someone else's
  # and no turn ends. Skipping it leaves the gate's own work per segment out of the timings.
  "${adb[@]}" shell am start-foreground-service -n "$service" \
    -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto --es proof_audio "$dir" --ez proof_skip_own_voice true
  local waited=0
  while (( waited < limit )); do
    sleep 10
    waited=$((waited + 10))
    idle_or_stop
    if "${adb[@]}" logcat -d -s RadioTurnProof | grep -q 'done files='; then break; fi
    if (( waited % 60 == 0 )); then
      echo "  ${waited}s: $("${adb[@]}" logcat -d -s RadioTurnProof | grep -c 'utterance=') utterances so far"
    fi
  done
  sleep 3
  step "PROOF: $dir"
  "${adb[@]}" logcat -d -v time -s RadioTurnProof
  step "turn ends, turn-model verdicts and keyword hits"
  radio_log "$package" RadioTurnTiming RadioVoiceFront RadioCall RadioCallService | tail -400
  "${adb[@]}" shell am start-foreground-service -n "$service" -a dev.burooj.cockpitradio.action.END_CALL >/dev/null 2>&1
  call_started=false
  sleep 3
  "${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground' || echo "(no services: call ended)"
}

run_set turnproof_latency 1200
run_set turnproof_keywords 600

# The trap deletes the proof audio, puts the volume back and reports the phone's state.
step "done"
