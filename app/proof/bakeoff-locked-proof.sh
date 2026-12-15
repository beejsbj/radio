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
# Exit codes: 0 done and brought back; 6 the wait hit its cap (BAKEOFF_MAX_WAIT_S, default 3600 s); 8 done, but the
# results didn't come back; 130 stopped by Ctrl-C, TERM or HUP; 1, 3, 4 and 7 stopped before the benchmark started.
# A stop leaves no process behind: before T-347 an orphaned `tee` and `sleep` kept the phone lock held after the script
# was gone. In the wait the stop is immediate; a TERM or HUP sent to the script alone during any other adb call takes
# effect when that call ends.
# On every exit after it has changed the phone (done, the cap, a stop), it stops the benchmark service, puts the media
# volume back to what it found and checks it is back, and brings the results so far back to OUT_DIR, so the next run
# under the lock starts on a quiet phone. Each of those adb calls has a time limit (BAKEOFF_ADB_CAP_S, default 10 s;
# BAKEOFF_PULL_CAP_S, default 120 s, for the results); when one fires, that adb and everything it started are stopped
# (TERM, then KILL), so a hung adb can't keep the lock held. Results that didn't come back stay on the phone: the log
# says where and gives the command to fetch them, OUT_DIR/PULL-CUT-OFF marks what did arrive as incomplete, and the
# next run moves them aside instead of clearing them.
# A closed terminal or SSH session doesn't stop the cleanup: the run ignores SIGPIPE, keeps the log file whole, and a
# HUP to the whole group runs the same cleanup as Ctrl-C. Only a SIGKILL skips it: then the volume stays at 0 and the
# benchmark runs to its end; run `adb shell cmd media_session volume --stream 3 --set N` by hand.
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

# The log: everything below goes to the log file, and to the terminal while someone reads it, through a tee this
# script owns and ends. SIGPIPE is ignored, so a terminal or SSH session that goes away can't kill the run before its
# cleanup (exit 141, volume left at 0); the forwarder drops the terminal's copy then, and tee, which writes the file,
# never sees the error. `$!` names the pipeline's last element: the forwarder, which ends when tee does.
log="$out/bakeoff-proof.log"
trap '' PIPE
exec 3>&1
fifo=$(mktemp -u "${TMPDIR:-/tmp}/bakeoff-log.XXXXXX")
mkfifo "$fifo" || exit 1
tee "$log" <"$fifo" | { cat >&3 2>/dev/null || cat >/dev/null; } &
log_pid=$!
exec >"$fifo" 2>&1
rm -f "$fifo"
nap_pid=""
found_volume=""
bench_started=0
fetch_tried=0
in_cleanup=0
stopped_by=""
adb_cap=${BAKEOFF_ADB_CAP_S:-10}
pull_cap=${BAKEOFF_PULL_CAP_S:-120}

# shellcheck disable=SC2329  # end_log, say, finish and stop run from the traps below
# End the log: close our end of the pipe so tee sees its end, and wait for it (at most 5 s; then it is stopped).
end_log() {
  exec >/dev/null 2>&1
  local tenths=50
  while kill -0 "$log_pid" 2>/dev/null && ((tenths-- > 0)); do sleep 0.1; done
  kill "$log_pid" 2>/dev/null
  wait "$log_pid" 2>/dev/null
}
# A line for the log file and the terminal: in the run, through tee; in the cleanup, to each. The terminal's copy is
# written by a subshell that points its own stdout at it: when nobody reads it any more, bash 3.2's echo keeps a
# failed line buffered and writes it again later.
# shellcheck disable=SC2329
say() { echo "$*"; if (( in_cleanup )); then (exec >&3; echo "$*") 2>/dev/null; fi; }
# shellcheck disable=SC2329
benchmark_listed() { [[ $("${adb[@]}" shell dumpsys activity services "$package" | grep -c VoiceBenchmarkService) != 0 ]]; }
# shellcheck disable=SC2329
bring_back() { "${adb[@]}" exec-out run-as "$package" tar cf - -C files/bench . | tar xf - -C "$out"; }
# Gone from the phone's list of services within 5 s of the stop.
# shellcheck disable=SC2329
benchmark_gone() { local tries=5; while benchmark_listed; do ((tries-- > 0)) || return 1; sleep 1; done; }
# Brings the results back once, within its cap. Back: marked fetched on the phone, so the next run clears them. Not
# back: they stay on the phone, and the next run moves them aside.
# shellcheck disable=SC2329
fetch_results() {
  fetch_tried=1
  if bounded "$pull_cap" bring_back; then
    bounded "$adb_cap" "${adb[@]}" shell "run-as $package touch files/bench/.pulled" >/dev/null 2>&1
    rm -f "$out/PULL-CUT-OFF"
    say "results brought back to $out"
  else
    # What did arrive may end in a cut file: the marker says so, beside it.
    echo "this pull was cut off at $pull_cap s; the whole results are on the phone in files/bench" >"$out/PULL-CUT-OFF"
    say "could not bring the results back over adb within $pull_cap s: they stay on the phone in files/bench, and the" \
      "next run keeps them. To fetch them: adb exec-out run-as $package tar cf - -C files/bench . | tar xf - -C $out"
    return 1
  fi
}
# On every exit: undo what the run changed on the phone (nothing, before the volume), and bring the results so far
# back. Its lines go straight to the log file, and to the terminal if anyone still reads it: tee may be gone.
# shellcheck disable=SC2329
finish() {
  # Not '': an ignored signal stays ignored in every child, and bounded's TERM must reach the adb it stops.
  trap : INT TERM HUP
  end_log
  exec >>"$log" 2>&1
  in_cleanup=1
  [[ -n $stopped_by ]] && say "stopped by $stopped_by"
  if (( bench_started )); then
    if bounded "$adb_cap" "${adb[@]}" shell am stopservice -n "$service" >/dev/null 2>&1; then say "benchmark service stopped"
    else say "could not stop the benchmark service over adb: check the phone"; fi
  fi
  if [[ -n $found_volume ]]; then
    bounded "$adb_cap" "${adb[@]}" shell cmd media_session volume --stream 3 --set "$found_volume" >/dev/null 2>&1
    local now; now=$(bounded "$adb_cap" volume)
    if [[ $now == "volume is $found_volume" ]]; then say "media volume put back to $found_volume ($now)"
    else say "media volume is NOT back to $found_volume (${now:-unreadable}): check the phone"; fi
  fi
  if (( bench_started )); then
    bounded "$adb_cap" benchmark_gone
    case $? in
      0) ;;
      124) say "could not tell whether the benchmark service is gone (adb did not answer): check the phone" ;;
      *) say "the benchmark service is still listed on the phone 5 s after the stop: check it" ;;
    esac
  fi
  (( bench_started && ! fetch_tried )) && fetch_results
}
# shellcheck disable=SC2329
stop() {
  trap : INT TERM HUP
  [ -n "$nap_pid" ] && kill "$nap_pid" 2>/dev/null
  stopped_by=$1
  exit 130
}
trap 'stop INT' INT
trap 'stop TERM' TERM
trap 'stop HUP' HUP
trap finish EXIT
# A sleep the traps can cut short: bash runs a trap only once a foreground command ends.
nap() { sleep "$1" & nap_pid=$!; wait "$nap_pid"; nap_pid=""; }

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }
volume() { "${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*'; }

step "phone state"
"${adb[@]}" get-state || exit 1
lock_state=$(locked)
echo "$lock_state"
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
# BAKEOFF_AWAKE=1 is for Burooj, standing at the phone with the screen on: the same run, unlocked, to
# see how much faster the engines are when Android lets the app use the big cores (see the note).
if [[ ${BAKEOFF_AWAKE:-0} != 1 ]]; then
  [[ $lock_state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }
fi
check_battery_saver || exit 7
wifi=$("${adb[@]}" shell "dumpsys connectivity | grep -c 'NetworkAgentInfo.*WIFI.*CONNECTED'" | tr -d '\r')
echo "Wi-Fi networks connected: $wifi"
[[ $wifi -ge 1 ]] || { echo "not on Wi-Fi: stopping before the model download"; exit 4; }
"${adb[@]}" shell "dumpsys battery | grep -E '^  (level|temperature|status|AC powered|USB powered):'" | tr -d '\r'

step "media volume to 0"
found_volume=$(volume | grep -Eo '[0-9]+$')
[[ -n $found_volume ]] || { echo "can't read media volume; stopping without touching it"; exit 1; }
echo "found media volume $found_volume; it goes back at the end"
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0 >/dev/null 2>&1
[[ $(volume) == "volume is 0" ]] || { echo "media volume is not 0; stopping"; exit 1; }
volume

step "install, clear the last run, hand over the sample list"
"${adb[@]}" install -r "$apk" || exit 1
# The last run's results are cleared only once they came back; otherwise they move aside.
aside=files/bench-kept-$(date -u +%Y%m%dT%H%M%SZ)
kept=$("${adb[@]}" shell "run-as $package sh -c 'if [ -e files/bench/results.json ] && [ ! -e files/bench/.pulled ]; then mv files/bench $aside && echo $aside; else rm -rf files/bench; fi; mkdir -p files/bench'" | tr -d '\r') || exit 1
[[ -n $kept ]] && echo "the last run's results never came back: kept on the phone in $kept"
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
fetch_results || brought=no
ls -l "$out" "$out/samples" 2>/dev/null
volume
echo "$(locked)  (the phone was never woken or unlocked)"

step "Radio's log"
radio_log "$package" RadioBench | tail -30
(( gave_up )) && exit 6
[[ ${brought:-} == no ]] && exit 8
exit 0
