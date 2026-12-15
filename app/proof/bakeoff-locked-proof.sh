#!/usr/bin/env bash
# T-212: run the voice bake-off on the S23+ while it is locked, and bring the results back.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
#     app/proof/bakeoff-locked-proof.sh APK SAMPLE_SPEC OUT_DIR [ROUNDS [REPLIES]]
#
# Run it on bjslab under the phone lock, as one script, so no other worker installs over the app
# while it runs. APK is the debug build; SAMPLE_SPEC comes from app/proof/make-sample-spec.py;
# OUT_DIR receives results.json, the WAV samples and the log. It never wakes or unlocks the phone,
# keeps media volume at 0 while it runs, and plays nothing: audio is rendered to buffers and files inside the app.
#
# It stops, changing nothing, when the phone is not locked (someone may be using it; set BAKEOFF_AWAKE=1
# only when you are the one using it) or is not on
# Wi-Fi (the first run downloads about a gigabyte of speech models).
#
# The wait for the benchmark is capped (BAKEOFF_MAX_WAIT_S, default 3600 s; then exit 6, results so far brought back).
# Ctrl-C, TERM or HUP stops the run with exit 130 and leaves no process behind: before T-347 an orphaned `tee` and
# `sleep` kept the phone lock held after the script was gone. In the wait the stop is immediate; a TERM or HUP sent to
# the script alone while adb installs or pulls the results takes effect when that command ends.
# On every exit after it has changed the phone (done, the cap, a stop), it stops the benchmark service and puts the
# media volume back to what it found (PR #50 round 1), so the next run under the lock starts on a quiet phone.
set -uo pipefail

apk=${1:?usage: bakeoff-locked-proof.sh APK SAMPLE_SPEC OUT_DIR [ROUNDS [REPLIES]]}
spec=${2:?sample spec}
out=${3:?output dir}
rounds=${4:-5}
replies=${5:-10}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
service=$package/.voice.VoiceBenchmarkService
adb=(adb -s "$serial")
# shellcheck source=app/proof/phone-checks.sh
source "$(dirname "$0")/phone-checks.sh"
mkdir -p "$out"

# The log: everything below goes to the terminal and to the log file, through a tee this script owns and ends.
exec 3>&1
fifo=$(mktemp -u "${TMPDIR:-/tmp}/bakeoff-log.XXXXXX")
mkfifo "$fifo" || exit 1
tee "$out/bakeoff-proof.log" <"$fifo" >&3 &
tee_pid=$!
exec >"$fifo" 2>&1
rm -f "$fifo"
nap_pid=""
found_volume=""
bench_started=0

# shellcheck disable=SC2329  # end_log, finish and stop run from the traps below
# End the log: close our end of the pipe so tee sees its end, and wait for it.
end_log() { exec 1>&3 2>&3; wait "$tee_pid" 2>/dev/null; }
# On every exit: undo what the run changed on the phone (nothing, before the volume), then end the log.
# shellcheck disable=SC2329
finish() {
  trap '' INT TERM HUP
  if (( bench_started )); then
    "${adb[@]}" shell am stopservice -n "$service" >/dev/null 2>&1 \
      && echo "benchmark service stopped" || echo "could not stop the benchmark service over adb: check the phone"
  fi
  if [[ -n $found_volume ]]; then
    "${adb[@]}" shell cmd media_session volume --stream 3 --set "$found_volume" >/dev/null 2>&1
    echo "media volume put back to $found_volume ($(volume))"
  fi
  end_log
}
# shellcheck disable=SC2329
stop() {
  trap '' INT TERM HUP
  [ -n "$nap_pid" ] && kill "$nap_pid" 2>/dev/null
  echo "stopped by $1"
  exit 130
}
trap 'stop INT' INT
trap 'stop TERM' TERM
trap 'stop HUP' HUP
trap finish EXIT
# A sleep the traps can cut short: bash runs a trap only once a foreground command ends.
nap() { sleep "$1" & nap_pid=$!; wait "$nap_pid"; nap_pid=""; }

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)' | head -1; }
volume() { "${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*'; }

step "phone state"
"${adb[@]}" get-state || exit 1
lock_state=$(locked)
echo "$lock_state"
"${adb[@]}" shell dumpsys power | grep -E 'mWakefulness=' | head -1
# BAKEOFF_AWAKE=1 is for Burooj, standing at the phone with the screen on: the same run, unlocked, to
# see how much faster the engines are when Android lets the app use the big cores (see the note).
if [[ ${BAKEOFF_AWAKE:-0} != 1 ]]; then
  [[ $lock_state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }
fi
check_battery_saver || exit 7
wifi=$("${adb[@]}" shell dumpsys connectivity | grep -c 'NetworkAgentInfo.*WIFI.*CONNECTED' || true)
echo "Wi-Fi networks connected: $wifi"
[[ $wifi -ge 1 ]] || { echo "not on Wi-Fi: stopping before the model download"; exit 4; }
"${adb[@]}" shell dumpsys battery | grep -E '^  (level|temperature|status|AC powered|USB powered)'

step "media volume to 0"
found_volume=$(volume | grep -Eo '[0-9]+$')
[[ -n $found_volume ]] || { echo "can't read media volume; stopping without touching it"; exit 1; }
echo "found media volume $found_volume; it goes back at the end"
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0 >/dev/null 2>&1
[[ $(volume) == "volume is 0" ]] || { echo "media volume is not 0; stopping"; exit 1; }
volume

step "install, clear the last run, hand over the sample list"
"${adb[@]}" install -r "$apk" || exit 1
"${adb[@]}" shell "run-as $package sh -c 'rm -rf files/bench; mkdir -p files/bench'" || exit 1
"${adb[@]}" push "$spec" /data/local/tmp/radio-samples.json >/dev/null
"${adb[@]}" shell "run-as $package cp /data/local/tmp/radio-samples.json files/bench/samples.json" || exit 1
"${adb[@]}" shell rm -f /data/local/tmp/radio-samples.json

step "start the benchmark by intent (phone stays locked)"
"${adb[@]}" logcat -c
bench_started=1
"${adb[@]}" shell am start-foreground-service -n "$service" -a dev.burooj.cockpitradio.action.RUN_BENCHMARK --ei rounds "$rounds" --ei replies "$replies"
nap 5
locked
"${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground|foregroundServiceType' | head -5

max_wait=${BAKEOFF_MAX_WAIT_S:-3600}
poll=${BAKEOFF_POLL_S:-15}
step "waiting for it to finish (status changes only; at most ${max_wait} s)"
last=""
gave_up=0
waited_from=$SECONDS
while :; do
  now=$("${adb[@]}" shell "run-as $package sh -c 'cat files/bench/status.txt 2>/dev/null; ls files/bench 2>/dev/null'" | tr '\n' ' ')
  status=${now#* }
  if [[ $status != "$last" ]]; then echo "$(date -u +%T) $status"; last=$status; fi
  case $now in *" done "*|*" failed "*) break;; esac
  if (( SECONDS - waited_from >= max_wait )); then
    echo "gave up after $((SECONDS - waited_from)) s: the benchmark is stopped at the end"
    gave_up=1
    break
  fi
  nap "$poll"
done

step "bring the results back"
"${adb[@]}" exec-out run-as "$package" tar cf - -C files/bench . | tar xf - -C "$out"
ls -l "$out" "$out/samples" 2>/dev/null
volume
echo "$(locked)  (the phone was never woken or unlocked)"

step "Radio's log"
radio_log "$package" RadioBench | tail -30
(( gave_up )) && exit 6
exit 0
