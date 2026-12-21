#!/usr/bin/env bash
# T-212: run the voice bake-off on the S23+ while it is locked, and bring the results back.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
#     app/proof/bakeoff-locked-proof.sh APK SAMPLE_SPEC OUT_DIR [ROUNDS [REPLIES]]
#
# Run it on bjslab under the phone lock, as one script, so no other worker installs over the app
# while it runs. `-o` keeps the lock's fd out of what the run starts, so nothing it leaves behind (an adb server it
# started) holds the lock; the run also starts the server itself with its files closed. APK is the debug build;
# SAMPLE_SPEC comes from app/proof/make-sample-spec.py; OUT_DIR receives results.json, the WAV samples and the log.
# It never wakes or unlocks the phone, keeps media volume at 0 while it runs, and plays nothing: audio is rendered to
# buffers and files inside the app.
#
# It stops, changing nothing, when the phone is not locked (someone may be using it; set BAKEOFF_AWAKE=1
# only when you are the one using it) or is not on
# Wi-Fi (the first run downloads about a gigabyte of speech models).
#
# Exit codes: 0 done and brought back; 6 the wait hit its cap (BAKEOFF_MAX_WAIT_S, default 3600 s); 8 could not verify
# the returned files; 9 adb was unavailable for three polls; 10 the worker ended without done or failed;
# 11 the benchmark failed but its diagnostics came back;
# 130 stopped by Ctrl-C, TERM or HUP; 1, 3, 4 and 7 stopped before the benchmark started.
# Every adb call has a time limit: BAKEOFF_ADB_CAP_S (default 10 s); BAKEOFF_PULL_CAP_S (120 s) for the results;
# BAKEOFF_INSTALL_CAP_S (300 s) for the install. A limit fires within its time plus 1 s; then that adb and everything
# it started get TERM, and KILL 1 s later. So a stalled adb can't hold the run, or the lock, past its limit, and the
# wait ends at its cap even when a status poll never answers.
# Ctrl-C, TERM or HUP stops the run within a second, or at the end of the adb call under way (its limit at most), and
# leaves no process behind: whatever adb the run had started is stopped first. Before T-347 an orphaned `tee` and
# `sleep` kept the phone lock held after the script was gone. A run started with `&` and no job control begins with
# SIGINT ignored, and then only TERM and HUP stop it.
# On exit after it has changed the phone, it tries to stop the benchmark service, restore and verify the original
# media volume (with one retry), and bring the results so far back to OUT_DIR. Results that
# didn't come back stay on the phone: the log says where and gives the command to fetch them, and
# OUT_DIR/PULL-CUT-OFF marks what did arrive as incomplete (a stop in the middle of the pull too). Results that came
# back are marked fetched only if the benchmark's worker had ended (files/bench/ended). An externally stopped worker's
# folder stays unmarked and is kept by the next run. After done, wait briefly for the marker. After a stop, wait up to
# BAKEOFF_STOP_WAIT_S (30 s) before fetching because the worker can still be writing. After three consecutive polls
# with adb unavailable, cleanup checks the connection once more. If it is still gone, it reports the volume to
# restore and leaves the folder on the phone. On reconnection, cleanup checks the worker before sending a stop.
# Copies are eligible to be marked fetched only with evidence of completion, failure or a stop by this script.
# The next run keeps every folder not marked fetched, moved aside to
# files/bench-kept-<time>, and gives the command again; when
# it can't move one aside, it stops before the benchmark starts (exit 1). Kept folders stay until someone removes them.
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
adb_cap=${BAKEOFF_ADB_CAP_S:-10}
pull_cap=${BAKEOFF_PULL_CAP_S:-120}
install_cap=${BAKEOFF_INSTALL_CAP_S:-300}
stop_wait=${BAKEOFF_STOP_WAIT_S:-30}
# Every adb call is bounded (phone-checks.sh); adb_long is for the two that take their own, longer limits.
adb=(bounded "$adb_cap" adb -s "$serial")
adb_long=(adb -s "$serial")
# shellcheck source=app/proof/phone-checks.sh
source "$(dirname "$0")/phone-checks.sh"
mkdir -p "$out"
# What bounded is running now, one file per process (bounded writes them), for a stop to end.
BOUNDED_DIR=$(mktemp -d "${TMPDIR:-/tmp}/bakeoff-bounded.XXXXXX") || exit 1
# An adb server this run starts outlives it, holding every file the run had open: under flock without -o, the lock's
# fd among them, for good. So the server is started first, with every file but stdin, stdout and stderr closed.
# shellcheck disable=SC2329
start_server() { local fd; for fd in $(seq 3 254); do eval "exec $fd>&-"; done 2>/dev/null; exec adb start-server; }
bounded "$adb_cap" start_server >/dev/null 2>&1

# The log: everything below goes to the log file, and to the terminal while someone reads it, through a tee this
# script owns and ends. SIGPIPE is ignored, so a terminal or SSH session that goes away can't kill the run before its
# cleanup (exit 141, volume left at 0); the forwarder drops the terminal's copy then, and tee, which writes the file,
# never sees the error. tee and the forwarder are started apart, through two FIFOs, so each has a pid of its own.
log="$out/bakeoff-proof.log"
trap '' PIPE
exec 3>&1
fifo=$(mktemp -u "${TMPDIR:-/tmp}/bakeoff-log.XXXXXX")
mkfifo "$fifo" "$fifo.term" || exit 1
{ cat >&3 2>/dev/null || cat >/dev/null; } <"$fifo.term" &
fwd_pid=$!
tee "$log" <"$fifo" >"$fifo.term" &
tee_pid=$!
exec >"$fifo" 2>&1
rm -f "$fifo" "$fifo.term"
nap_pid=""
found_volume=""
bench_started=0
transport_lost=0
worker_stopped=0
worker_failed=0
fetch_tried=0
pull_open=0
in_cleanup=0
stopped_by=""

# shellcheck disable=SC2329  # end_log, say, finish and stop run from the traps below
# End the log: close our end of the FIFO so tee sees its end, give it at most 5 s, then stop it and the forwarder.
# Never `wait` on them: tee ends only when every writer has closed the FIFO.
end_log() {
  exec >/dev/null 2>&1
  local tenths=50
  while kill -0 "$tee_pid" 2>/dev/null && ((tenths-- > 0)); do sleep 0.1; done
  # shellcheck disable=SC2046  # one word per pid
  kill $(process_tree "$tee_pid") $(process_tree "$fwd_pid") 2>/dev/null
}
# Stop what the run started and is still running, but the log's tee and forwarder: whatever bounded runs, and every
# other child of the script (a stalled pull, a $(...) waiting on one). TERM, then KILL after 1 s. A stop can come in
# the middle of a bounded call, and what it runs ignores INT (a script's background job does), or holds the log's FIFO.
# shellcheck disable=SC2329
stop_work() {
  local p f tree="" grace=10
  for f in "$BOUNDED_DIR"/*; do [ -e "$f" ] && kill -0 "${f##*/}" 2>/dev/null && tree="$tree $(process_tree "${f##*/}")"; done
  for p in $(pgrep -P $$); do
    [[ $p == "$tee_pid" || $p == "$fwd_pid" ]] || tree="$tree $(process_tree "$p")"
  done
  [[ -n ${tree// /} ]] || return 0
  # shellcheck disable=SC2086  # one word per pid
  kill -TERM $tree 2>/dev/null
  # shellcheck disable=SC2086
  while kill -0 $tree 2>/dev/null && ((grace-- > 0)); do sleep 0.1; done
  # shellcheck disable=SC2086
  kill -KILL $tree 2>/dev/null
}
# A line for the log file and the terminal: in the run, through tee; in the cleanup, to each. The terminal's copy is
# written by a subshell that points its own stdout at it: when nobody reads it any more, bash 3.2's echo keeps a
# failed line buffered and writes it again later.
# shellcheck disable=SC2329
say() { echo "$*"; if (( in_cleanup )); then (exec >&3; echo "$*") 2>/dev/null; fi; }
# shellcheck disable=SC2329
benchmark_listed() { [[ $("${adb[@]}" shell dumpsys activity services "$package" | grep -c VoiceBenchmarkService) != 0 ]]; }
# exec-out and tar can both return zero after a cut stream. Verify the phone's receipt, printed only after tar
# finishes. The final byte before the newline identifies a done, failed or interrupted worker. A stale
# results.json in OUT_DIR is no evidence of a new result. Keep extracting even if the copy is interrupted.
# shellcheck disable=SC2329
bring_back() {
  local receipt="RADIO_BENCH_END_${BOUNDED_DIR##*.}" pipe="$BOUNDED_DIR/pull.pipe" tail_file="$BOUNDED_DIR/pull.tail"
  local reader transfer=0 unpack=0
  mkfifo "$pipe" || return 1
  tail -c "$(( ${#receipt} + 2 ))" <"$pipe" >"$tail_file" &
  reader=$!
  "${adb_long[@]}" exec-out run-as "$package" sh -c "
    cd files/bench && tar cf - . || exit 1
    if [ -e failed ]; then state=F
    elif [ -e done ]; then [ -s results.json ] || exit 1; state=D
    else state=P; fi
    printf '%s%s\\n' '$receipt' \"\$state\"" |
    tee "$pipe" | {
      tar xf - -C "$out" || unpack=$?
      # tar can stop reading at its end blocks, before the phone sends the receipt.
      cat >/dev/null
      (( unpack == 0 ))
    } || transfer=$?
  wait "$reader" || return 1
  (( transfer == 0 )) || return 1
  if printf '%sF\n' "$receipt" | cmp -s - "$tail_file"; then return 11; fi
  if (( in_cleanup )) && printf '%sP\n' "$receipt" | cmp -s - "$tail_file"; then return 0; fi
  printf '%sD\n' "$receipt" | cmp -s - "$tail_file"
}
# The command that fetches a folder of Radio's on the phone into OUT_DIR, for the log.
fetch_command() { echo "adb -s $serial exec-out run-as $package tar cf - -C $1 . | tar xf - -C $out"; }
device_connected() {
  local state
  state=$("${adb[@]}" get-state 2>/dev/null) && [[ $state == device ]]
}
# Read ended first: if present, done or failed must already be visible when either was written.
worker_report() {
  "${adb[@]}" shell "run-as $package sh -c '[ -r files/bench ] && [ -x files/bench ] || exit 1
    state=running; for marker in ended done failed; do
      [ ! -e files/bench/\$marker ] || state=\$marker
    done; echo \$state; cat files/bench/status.txt 2>/dev/null || :'" | tr -d '\r'
}
# Gone from the phone's list of services within 5 s of the stop.
# shellcheck disable=SC2329
benchmark_gone() { local tries=5; while benchmark_listed; do ((tries-- > 0)) || return 1; sleep 1; done; }
# The benchmark's worker has stopped writing: it writes files/bench/ended last, however it ended (T-364). The service
# leaving the phone's list doesn't say that: a cancelled worker finishes the synthesis it is in first.
# shellcheck disable=SC2329
worker_ended() { "${adb[@]}" shell "run-as $package test -e files/bench/ended" >/dev/null 2>&1; }
# shellcheck disable=SC2329
wait_worker() { local tries=$1; until worker_ended; do ((tries-- > 0)) || return 1; sleep 1; done; }
# Brings the results back once, within its cap. Back, from a worker that had ended before the copy: marked fetched on
# the phone, so the next run clears them. Back from a worker that may still write, or not back: they stay on the
# phone, and the next run moves them aside. $1 is 1 when the worker had ended and the folder may be marked fetched.
# shellcheck disable=SC2329
fetch_results() {
  local pulled=0
  fetch_tried=1
  # Until the pull ends, what arrives may be cut: a stop in the middle leaves the marker and the cleanup's pointer.
  pull_open=1
  echo "this pull didn't finish; the whole results are on the phone in files/bench" >"$out/PULL-CUT-OFF"
  bounded "$pull_cap" bring_back || pulled=$?
  if (( pulled == 0 || pulled == 11 )); then
    if (( pulled == 11 )); then worker_failed=1; say "benchmark failed; its diagnostics came back"; fi
    pull_open=0
    rm -f "$out/PULL-CUT-OFF"
    if (( $1 )) && "${adb[@]}" shell "run-as $package touch files/bench/.pulled" >/dev/null 2>&1; then
      say "results brought back to $out"
    elif (( worker_stopped )); then
      say "interrupted results brought back to $out; the next run also keeps their folder on the phone"
    else
      say "results brought back to $out, but not marked fetched on the phone: the next run keeps them aside too"
    fi
  else
    pull_open=0
    echo "could not verify a complete pull; the source files stay on the phone in files/bench" >"$out/PULL-CUT-OFF"
    say "could not verify a complete pull over adb (limit $pull_cap s): they stay on the phone in files/bench until the" \
      "next run, which moves them aside and says where. To fetch them: $(fetch_command files/bench)"
    return 1
  fi
}
# shellcheck disable=SC2329
restore_volume() {
  "${adb[@]}" shell cmd media_session volume --stream 3 --set "$found_volume" >/dev/null 2>&1
  now=$(volume)
  [[ $now == "volume is $found_volume" ]]
}
# shellcheck disable=SC2329
finish_phone() {
  local now="" volume_again=0 ended=0 can_mark_fetched=0 active=1
  if (( transport_lost )); then
    if ! device_connected; then
      say "adb is still unavailable: could not confirm that the benchmark service stopped"
      say "media volume could not be restored to $found_volume over adb. After reconnecting: adb -s $serial shell" \
        "cmd media_session volume --stream 3 --set $found_volume"
      say "the results stay on the phone in files/bench until the next run, which moves them aside and says where." \
        "To fetch them: $(fetch_command files/bench)"
      return
    fi
    say "adb reconnected: stopping the benchmark, restoring media volume and fetching its results"
    # An ended marker alone can't distinguish a stop during the disconnect from our own stop.
    active=0
    if now=$(worker_report); then
      case ${now%%$'\n'*} in
        done|failed) can_mark_fetched=1 ;;
        ended) worker_stopped=1 ;;
        running)
          now=${now#*$'\n'}
          case ${now#* } in starting:*|round\ *|samples:*) active=1 ;; esac
          ;;
      esac
    fi
  fi
  if (( bench_started )); then
    # Another stop may have won since the status read. Keep the folder unless our stop is confirmed.
    # Android 12's am can return -1 (255) even on success. Handle that on the phone so a
    # failed adb transport still fails the check. The last line must confirm this stop.
    if now=$("${adb[@]}" shell "am stopservice -n $service 2>&1 || [ \$? -eq 255 ]" 2>/dev/null | tr -d '\r') &&
        [[ ${now##*$'\n'} == "Service stopped" ]]; then
      say "benchmark service stopped"
      if (( active )); then can_mark_fetched=1; fi
    else say "could not stop the benchmark service over adb: check the phone"; fi
  fi
  # A stop in the middle of the run's own pull: what arrived is marked as cut (fetch_results), and here is where the
  # rest is. The cleanup doesn't pull again: a stop asked for an end.
  (( pull_open )) && say "the pull was cut by the stop: the results stay on the phone in files/bench until the next" \
    "run, which moves them aside and says where. To fetch them: $(fetch_command files/bench)"
  if [[ -n $found_volume ]]; then
    if restore_volume; then say "media volume put back to $found_volume ($now)"; else volume_again=1; fi
  fi
  if (( bench_started )); then
    bounded "$adb_cap" benchmark_gone
    case $? in
      0) ;;
      124) say "could not tell whether the benchmark service is gone (adb did not answer): check the phone" ;;
      *) say "the benchmark service is still listed on the phone 5 s after the stop: check it" ;;
    esac
    if (( ! fetch_tried && ! worker_stopped )); then
      if bounded $((stop_wait + adb_cap)) wait_worker "$stop_wait" && (( can_mark_fetched )); then ended=1; fi
    fi
  fi
  (( bench_started && ! fetch_tried )) && fetch_results "$ended"
  # One more try at the volume, after the rest: a set the phone dropped, or a read a second signal cut.
  if (( volume_again )); then
    if restore_volume; then say "media volume put back to $found_volume on a second try ($now)"
    else say "media volume is NOT back to $found_volume (${now:-unreadable}) after two tries: check the phone"; fi
  fi
}
# On every exit: undo what the run changed on the phone and bring the results so far back when adb is available.
# The cleanup writes directly to the log and to the terminal if anyone still reads it: tee may be gone.
# shellcheck disable=SC2329
finish() {
  # Not '': an ignored signal stays ignored in every child, and bounded's TERM must reach the adb it stops.
  trap : INT TERM HUP
  stop_work
  end_log
  exec >>"$log" 2>&1
  in_cleanup=1
  [[ -n $stopped_by ]] && say "stopped by $stopped_by"
  finish_phone
  # Again: a second signal in the cleanup can cut a bounded call's own shell, which leaves its command running.
  stop_work
  rm -rf "$BOUNDED_DIR"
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
bounded "$install_cap" "${adb_long[@]}" install -r "$apk" || exit 1
# The last run's folder is cleared only if its results came back (.pulled). A run that started the benchmark (.started)
# and whose results didn't come back left it to be kept: it moves aside. results.json can't say: the benchmark writes it
# only after its last round.
aside=files/bench-kept-$(date -u +%Y%m%dT%H%M%SZ)
kept=$("${adb[@]}" shell "run-as $package sh -c 'if [ -e files/bench/.started ] && [ ! -e files/bench/.pulled ]; then mv files/bench $aside && echo $aside || { echo KEEP_FAILED; exit 0; }; else rm -rf files/bench; fi; mkdir -p files/bench'" | tr -d '\r') || exit 1
if [[ $kept == KEEP_FAILED || $kept == *$'\n'KEEP_FAILED ]]; then
  echo "could not move the last run's results aside (files/bench, results that never came back): stopping before the" \
    "benchmark starts, so they aren't mixed with a new run's. To fetch them: $(fetch_command files/bench)"
  exit 1
fi
[[ -n $kept ]] && echo "the last run's results never came back: kept on the phone in $kept. To fetch them: $(fetch_command "$kept")"
"${adb[@]}" push "$spec" /data/local/tmp/radio-samples.json >/dev/null
"${adb[@]}" shell "run-as $package cp /data/local/tmp/radio-samples.json files/bench/samples.json" || exit 1
"${adb[@]}" shell rm -f /data/local/tmp/radio-samples.json

step "start the benchmark by intent (phone stays locked)"
"${adb[@]}" logcat -c
"${adb[@]}" shell "run-as $package touch files/bench/.started" || exit 1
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
lost_polls=0
waited_from=$SECONDS
while :; do
  if now=$(worker_report) && [[ -n $now ]]; then
    lost_polls=0
    status=${now#*$'\n'}
    status=${status#* }
    if [[ $status != "$last" ]]; then echo "$(date -u +%T) $status"; last=$status; fi
    case ${now%%$'\n'*} in
      done|failed) break ;;
      ended)
        worker_stopped=1
        echo "benchmark worker ended before completion; keeping its interrupted folder on the phone"
        exit 10 ;;
    esac
  elif device_connected; then
    # A failed phone shell command alone doesn't establish a lost link.
    lost_polls=0
  else
    ((lost_polls += 1))
    if (( lost_polls >= 3 )); then
      transport_lost=1
      echo "adb unavailable for $lost_polls consecutive polls; ending the benchmark wait"
      exit 9
    fi
  fi
  if (( SECONDS - waited_from >= max_wait )); then
    echo "gave up after $((SECONDS - waited_from)) s: the benchmark is stopped at the end"
    gave_up=1
    break
  fi
  nap "$poll"
done

step "bring the results back"
# A benchmark the cap cut short is still writing: the cleanup stops it first, then brings the results back.
if (( gave_up )); then echo "after the stop, in the cleanup"
else
  # The worker publishes ended just after done. Wait for the marker before taking a copy eligible for cleanup.
  ended=0; if bounded $((3 + adb_cap)) wait_worker 3; then ended=1; fi
  fetch_results "$ended" || brought=no
fi
ls -l "$out" "$out/samples" 2>/dev/null
volume
echo "$(locked)  (the phone was never woken or unlocked)"

step "Radio's log"
radio_log "$package" RadioBench | tail -30
(( gave_up )) && exit 6
[[ ${brought:-} == no ]] && exit 8
(( worker_failed )) && exit 11
exit 0
