#!/usr/bin/env bash
# Tests for app/proof/bakeoff-locked-proof.sh (T-347 item 5), against a stand-in phone: the wait for the benchmark
# ends at its cap, and Ctrl-C or a TERM stops the run at once and leaves no process behind. Before T-347 an orphaned
# `tee` and `sleep` kept the phone lock held after the script was gone. PR #50 round 1: every exit after the run changed
# the phone stops the benchmark and puts the volume back, and Radio's log brings no other app's crash to bjslab.
# PR #50 round 2: so does a HUP to the whole group, or a reader of the output that goes away, and every stop brings the
# results so far back.
#
#   bash app/proof/test-bakeoff-locked-proof.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
script="$here/bakeoff-locked-proof.sh"
work=$(mktemp -d)
trap '[ -n "${KEEP:-}" ] || rm -rf "$work"' EXIT; [ -z "${KEEP:-}" ] || echo "work kept: $work"
failed=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; failed=$((failed + 1)); fi; }

# The stand-in phone: locked, on Wi-Fi, media volume in $FAKE_DIR/volume, and a benchmark whose status is
# FAKE_BENCH_STATUS. Radio's own folder is $FAKE_DIR/app: `run-as` commands really run there, and the benchmark, once
# started, has written files/bench/results.json. FAKE_HANG (a regex on the command) makes that adb call never answer,
# as a stalled link does: it waits on a child of its own. FAKE_HANG_AFTER_STOP=1 hangs it only after the stop was sent;
# FAKE_STUBBORN=1 makes the hung call, and its child, ignore TERM; otherwise a TERM it gets lands in $FAKE_DIR/signals
# (a shell can't trap a signal it started with ignored).
# Every command lands in $FAKE_DIR/calls; what the phone's shell gives back, in $STAND_IN_EGRESS.
mkdir -p "$work/bin" "$work/phone/app/files"
cat >"$work/bin/adb" <<'SH'
#!/usr/bin/env bash
# shellcheck source=app/proof/stand-in-phone.sh
source "$STAND_IN_PHONE"
[ "$1" = -s ] && shift 2
echo "$*" >>"$FAKE_DIR/calls"
if [ -n "${FAKE_HANG:-}" ] && [[ "$*" =~ $FAKE_HANG ]]; then
  if [ "${FAKE_HANG_AFTER_STOP:-}" != 1 ] || grep -q 'am stopservice' "$FAKE_DIR/calls"; then
    if [ -n "${FAKE_STUBBORN:-}" ]; then trap '' TERM # an adb that doesn't stop on TERM: only KILL ends it
    else trap 'echo "TERM: $*" >>"$FAKE_DIR/signals"; exit 143' TERM # a TERM it can act on, as adb's own cleanup
    fi
    sleep "$FAKE_SLEEP" & wait $!
  fi
fi
pkg=dev.burooj.cockpitradio
case "$*" in
  get-state) echo device ;;
  "shell settings get global low_power") echo "${FAKE_LOW_POWER-0}" ;;
  "install "*) echo installed >>"${FAKE_LOG:-/dev/null}" ;;
  *"dumpsys window"*|*"dumpsys power"*|*"dumpsys connectivity"*|*"dumpsys battery"*) stand_in_phone "$@" ;;
  *"media_session volume --stream 3 --get"*) echo "volume is $(cat "$FAKE_DIR/volume")" ;;
  *"media_session volume --stream 3 --set"*) echo "${@: -1}" >"$FAKE_DIR/volume" ;;
  *"logcat -d"*) stand_in_phone "$@" ;;
  *"files/bench/status.txt"*) printf '12345 %s\nsamples.json\n' "${FAKE_BENCH_STATUS:-running round 1}" ;;
  "shell run-as $pkg cp /data/"*) : ;;
  "shell run-as $pkg "*) (cd "$FAKE_DIR/app" && eval "${2#run-as $pkg }") ;;
  "exec-out run-as $pkg "*) (cd "$FAKE_DIR/app" && "${@:4}") ;;
  *"am start-foreground-service"*) mkdir -p "$FAKE_DIR/app/files/bench" && echo '{"rounds": 1}' >"$FAKE_DIR/app/files/bench/results.json" ;;
  # The benchmark's service is listed until it is stopped.
  *"dumpsys activity services"*) grep -q 'am stopservice' "$FAKE_DIR/calls" || echo "  * ServiceRecord{1 u0 dev.burooj.cockpitradio/.voice.VoiceBenchmarkService}" ;;
  *) : ;;
esac
SH
chmod +x "$work/bin/adb"
# A cap on every run, so a broken stop can't hang the test.
export PATH="$work/bin:$PATH" ANDROID_SERIAL=fake BAKEOFF_POLL_S=1 BAKEOFF_MAX_WAIT_S=20
# The hung adb's child sleeps for a length of its own, so the checks see only this test's processes.
export FAKE_SLEEP=4242.$$
export STAND_IN_PHONE="$here/stand-in-phone.sh" STAND_IN_EGRESS="$work/phone/egress" FAKE_DIR="$work/phone"
touch "$work/app.apk" "$work/spec.json"
# shellcheck source=app/proof/stand-in-phone.sh
source "$here/stand-in-phone.sh"

# A fresh phone for each run: media volume 7, no commands yet, nothing given back.
fresh() { echo 7 >"$FAKE_DIR/volume"; : >"$FAKE_DIR/calls"; : >"$FAKE_DIR/signals"; : >"$STAND_IN_EGRESS"; rm -rf "$FAKE_DIR/app/files"; mkdir -p "$FAKE_DIR/app/files"; }
# The phone as the run left it: the volume it found, and the benchmark stopped.
left_quiet() { # name
  check "$1: the media volume is back to what was found" 7 "$(cat "$FAKE_DIR/volume")"
  check "$1: the benchmark was stopped on the phone" 1 "$(grep -c 'am stopservice -n dev.burooj.cockpitradio/.voice.VoiceBenchmarkService' "$FAKE_DIR/calls")"
}
# The results so far came back to bjslab (the next run clears them on the phone).
brought_back() { # name out-dir
  check "$1: the results so far came back" yes "$([ -s "$2/results.json" ] && echo yes || echo no)"
}

# Processes still in the run's process group (the script's own, and anything it left behind).
left_in() { pgrep -g "$1" 2>/dev/null | wc -l | tr -d ' '; }
# Wait (at most 10 s) for the run to reach the wait loop.
wait_for_loop() { for _ in $(seq 1 100); do grep -q "waiting for it to finish" "$1" 2>/dev/null && return 0; sleep 0.1; done; return 1; }

# 1. A benchmark that finishes: exit 0.
fresh
FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out1" >"$work/run1.log" 2>&1
check "a finished benchmark: exit 0" 0 $?
check "a finished benchmark: the log file has the whole run" yes "$(grep -q "Radio's log" "$work/out1/bakeoff-proof.log" && echo yes || echo no)"
left_quiet "a finished benchmark"
check "a finished benchmark: the volume was 0 while it ran" yes "$(grep -q 'volume --stream 3 --set 0' "$FAKE_DIR/calls" && echo yes || echo no)"
# Radio's log: its own crash comes back; another app's crash never leaves the phone.
check "Radio's log: Radio's own crash is in it" yes "$(grep -q "radio's own crash" "$work/out1/bakeoff-proof.log" && echo yes || echo no)"
check "every line that left the phone is Radio's or the phone's own state (allowlist)" 0 "$(stand_in_foreign "$STAND_IN_EGRESS" | wc -l | tr -d ' ')"

# 2. A benchmark that never finishes: the wait ends at its cap, and the pipe the output goes to closes.
fresh
start=$SECONDS
BAKEOFF_MAX_WAIT_S=2 bash "$script" "$work/app.apk" "$work/spec.json" "$work/out2" 2>&1 | cat >"$work/run2.log"
status=${PIPESTATUS[0]}
check "never finished: exit 6 at the cap" 6 "$status"
check "never finished: says it gave up" yes "$(grep -q "gave up after" "$work/run2.log" && echo yes || echo no)"
check "never finished: done within 15 s (no orphan holding the output)" yes "$( (( SECONDS - start < 15 )) && echo yes || echo no)"
left_quiet "never finished"
brought_back "never finished" "$work/out2"

# 2b. PR #50 round 2: the reader of the run's output goes away during the wait (an SSH session that drops, a closed
# pipe). Before round 2 the next line written raised SIGPIPE: exit 141, the volume left at 0, nothing brought back.
fresh
mkfifo "$work/reader"
BAKEOFF_MAX_WAIT_S=3 bash "$script" "$work/app.apk" "$work/spec.json" "$work/out7" >"$work/reader" 2>&1 &
pid=$!
while IFS= read -r line; do case $line in *"waiting for it to finish"*) break ;; esac; done <"$work/reader"
wait "$pid"
check "the reader went away: exit 6 at the cap" 6 $?
left_quiet "the reader went away"
brought_back "the reader went away" "$work/out7"
check "the reader went away: the log file says it gave up" yes "$(grep -q "gave up after" "$work/out7/bakeoff-proof.log" && echo yes || echo no)"
check "the reader went away: the log file says the volume went back" yes "$(grep -q "media volume put back to 7" "$work/out7/bakeoff-proof.log" && echo yes || echo no)"

# T-347 item 6: Battery Saver on stops the run before it installs anything; BATTERY_SAVER_OK=yes runs it anyway.
fresh
FAKE_LOW_POWER=1 FAKE_LOG="$work/installs5" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out5" >"$work/run5.log" 2>&1
check "Battery Saver on: exit 7" 7 $?
check "Battery Saver on: nothing installed" no "$([ -s "$work/installs5" ] && echo yes || echo no)"
check "Battery Saver on: says why" yes "$(grep -q "Battery Saver is on" "$work/run5.log" && echo yes || echo no)"
check "Battery Saver on: the volume was never set" 0 "$(grep -c 'volume --stream 3 --set' "$FAKE_DIR/calls")"
check "Battery Saver on: no benchmark to stop" 0 "$(grep -c 'am stopservice' "$FAKE_DIR/calls")"
FAKE_LOW_POWER=1 BATTERY_SAVER_OK=yes FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out6" >"$work/run6.log" 2>&1
check "Battery Saver on, BATTERY_SAVER_OK=yes: runs" 0 $?
check "Battery Saver on, BATTERY_SAVER_OK=yes: the log marks it" yes "$(grep -q "not comparable" "$work/out6/bakeoff-proof.log" && echo yes || echo no)"

set -m # each run in its own process group, as a run under flock from a terminal is

# 3. Ctrl-C: SIGINT to the whole group.
# A shell started with & where job control is off begins with SIGINT ignored, and can't trap it: then the script can't
# either, and Ctrl-C does nothing. That is the runner, not the script, so the case is skipped, and says so.
if [ "$(bash -c 'trap "echo trapped" INT; kill -INT $$; sleep 1')" != trapped ]; then
  echo "SKIP Ctrl-C: SIGINT is ignored in this shell (started with & and no job control); run the test in the foreground"
else
  fresh
  bash "$script" "$work/app.apk" "$work/spec.json" "$work/out3" >"$work/run3.log" 2>&1 &
  pid=$!
  wait_for_loop "$work/run3.log"
  check "Ctrl-C: the run reached the wait loop" yes "$(grep -q "waiting for it to finish" "$work/run3.log" && echo yes || echo no)"
  kill -INT -- "-$pid"
  wait "$pid"
  check "Ctrl-C: exit 130" 130 $?
  sleep 1
  check "Ctrl-C: nothing left running" 0 "$(left_in "$pid")"
  left_quiet "Ctrl-C"
fi

# 4. TERM to the script alone (a killed flock, a supervisor): its tee and sleep must not outlive it.
fresh
bash "$script" "$work/app.apk" "$work/spec.json" "$work/out4" >"$work/run4.log" 2>&1 &
pid=$!
wait_for_loop "$work/run4.log"
kill -TERM "$pid"
wait "$pid"
check "TERM to the script: exit 130" 130 $?
sleep 1
check "TERM to the script: nothing left running (no tee, no sleep)" 0 "$(left_in "$pid")"
check "TERM to the script: the log says it stopped" yes "$(grep -q "stopped by TERM" "$work/out4/bakeoff-proof.log" && echo yes || echo no)"
left_quiet "TERM to the script"
check "TERM to the script: the log says the volume went back" yes "$(grep -q "media volume put back to 7" "$work/out4/bakeoff-proof.log" && echo yes || echo no)"
brought_back "TERM to the script" "$work/out4"
pkill -g "$pid" 2>/dev/null

# 8. PR #50 round 2: HUP to the whole group (the terminal or SSH session closing), which ends tee with it. Before round 2
# the cleanup's first line raised SIGPIPE: exit 141, the volume left at 0, nothing brought back.
fresh
bash "$script" "$work/app.apk" "$work/spec.json" "$work/out8" >"$work/run8.log" 2>&1 &
pid=$!
wait_for_loop "$work/run8.log"
kill -HUP -- "-$pid"
wait "$pid"
check "HUP to the group: exit 130" 130 $?
sleep 1
check "HUP to the group: nothing left running" 0 "$(left_in "$pid")"
left_quiet "HUP to the group"
brought_back "HUP to the group" "$work/out8"
check "HUP to the group: the log file says it stopped" yes "$(grep -q "stopped by HUP" "$work/out8/bakeoff-proof.log" && echo yes || echo no)"
pkill -g "$pid" 2>/dev/null

# PR #50 round 3: an adb that never answers during the cleanup. Each call the cleanup makes has a time limit
# (BAKEOFF_ADB_CAP_S, 10 s; BAKEOFF_PULL_CAP_S, 120 s for the results), and when it fires the call and everything it
# started is gone, so nothing is left holding the phone lock (fd 9 here, as flock's). Before round 3 the cleanup
# ignored TERM and so did every adb it started: the caps never fired, and the run hung with the lock held.
# A run in its own group with fd 9 on the lock, given up at $1 s (its group killed then: a failure). What is still
# running, and what holds the lock, is read before that kill. With hung_hup set, the group gets a HUP once the run is
# in its wait.
hung_hup=""
hung_run() { # seconds-allowed out-dir [env...]
  local allowed=$1 dir=$2 pid start=$SECONDS
  shift 2
  env "$@" bash "$script" "$work/app.apk" "$work/spec.json" "$dir" >"$dir.log" 2>&1 9>"$work/lock" &
  pid=$!
  if [ -n "$hung_hup" ]; then wait_for_loop "$dir.log" && kill -HUP -- "-$pid"; fi
  while kill -0 "$pid" 2>/dev/null && (( SECONDS - start < allowed )); do sleep 0.2; done
  sleep 0.5
  hung_procs=$(pgrep -f "sleep $FAKE_SLEEP|$work/bin/adb" 2>/dev/null | wc -l | tr -d ' ')
  hung_lock=$(lsof -t "$work/lock" 2>/dev/null | tr '\n' ' ')
  if kill -0 "$pid" 2>/dev/null; then
    kill -KILL -- "-$pid" 2>/dev/null; pkill -KILL -f "sleep $FAKE_SLEEP" 2>/dev/null; wait "$pid" 2>/dev/null
    hung_status=hung
  else
    wait "$pid"; hung_status=$?
  fi
  hung_took=$((SECONDS - start))
}
nothing_left() { # name
  check "$1: no adb, and nothing an adb started, still running" 0 "$hung_procs"
  check "$1: nothing holds the phone lock" "" "$hung_lock"
}
caps=(BAKEOFF_ADB_CAP_S=2 BAKEOFF_PULL_CAP_S=3)

# 9. The stop never answers (a finished benchmark): the cap fires, the rest of the cleanup still runs, exit 0.
fresh
hung_run 40 "$work/out9" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='am stopservice'
check "stop hangs: exit 0, the run's own" 0 "$hung_status"
check "stop hangs: the cleanup ends within its caps" yes "$( (( hung_took < 20 )) && echo yes || echo "no ($hung_took s)")"
check "stop hangs: says the stop didn't go through" yes "$(grep -q "could not stop the benchmark service" "$work/out9/bakeoff-proof.log" && echo yes || echo no)"
check "stop hangs: the volume is still put back" 7 "$(cat "$FAKE_DIR/volume")"
check "stop hangs: the hung adb was asked to stop (TERM) before anything was killed" 1 "$(grep -c 'TERM: shell am stopservice' "$FAKE_DIR/signals")"
nothing_left "stop hangs"

# 10. The check that the benchmark left the phone's list never answers.
fresh
hung_run 40 "$work/out10" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='dumpsys activity services' FAKE_HANG_AFTER_STOP=1
check "dump hangs: exit 0" 0 "$hung_status"
check "dump hangs: the cleanup ends within its caps" yes "$( (( hung_took < 20 )) && echo yes || echo "no ($hung_took s)")"
check "dump hangs: says it couldn't tell" yes "$(grep -q "could not tell whether the benchmark service is gone" "$work/out10/bakeoff-proof.log" && echo yes || echo no)"
nothing_left "dump hangs"

# 11. Putting the volume back never answers, and the adb doesn't stop on TERM.
fresh
hung_run 40 "$work/out11" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='volume --stream 3 --set [1-9]' FAKE_STUBBORN=1
check "volume hangs: exit 0" 0 "$hung_status"
check "volume hangs: the cleanup ends within its caps" yes "$( (( hung_took < 20 )) && echo yes || echo "no ($hung_took s)")"
check "volume hangs: says the volume is not back" yes "$(grep -q "media volume is NOT back to 7" "$work/out11/bakeoff-proof.log" && echo yes || echo no)"
nothing_left "volume hangs"

# 12. A HUP in the wait, then the results pull never answers: exit 130, and the results are kept on the phone, where
# the next run leaves them, with the command to fetch them.
fresh
hung_hup=1 hung_run 40 "$work/out12" "${caps[@]}" FAKE_HANG='exec-out run-as'
check "pull hangs after a HUP: exit 130" 130 "$hung_status"
check "pull hangs after a HUP: the cleanup ends within its caps" yes "$( (( hung_took < 20 )) && echo yes || echo "no ($hung_took s)")"
check "pull hangs after a HUP: says where the results are, and how to fetch them" yes "$(grep -q "they stay on the phone in files/bench.*To fetch them: adb exec-out run-as dev.burooj.cockpitradio tar cf - -C files/bench" "$work/out12/bakeoff-proof.log" && echo yes || echo no)"
check "pull hangs after a HUP: what arrived is marked incomplete" yes "$([ -s "$work/out12/PULL-CUT-OFF" ] && echo yes || echo no)"
check "pull hangs after a HUP: the results are still on the phone" yes "$([ -s "$FAKE_DIR/app/files/bench/results.json" ] && echo yes || echo no)"
left_quiet "pull hangs after a HUP"
nothing_left "pull hangs after a HUP"

# 13. A finished benchmark whose results never come back: exit 8, not 0. The next run keeps them on the phone, in a
# folder of their own, and says so; its own results, once back, are marked fetched, so the run after clears them.
fresh
hung_run 40 "$work/out13" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='exec-out run-as'
check "pull hangs at the end: exit 8, results not back" 8 "$hung_status"
check "pull hangs at the end: the cleanup ends within its caps" yes "$( (( hung_took < 20 )) && echo yes || echo "no ($hung_took s)")"
check "pull hangs at the end: it doesn't try the pull twice" 1 "$(grep -c 'exec-out run-as' "$FAKE_DIR/calls")"
nothing_left "pull hangs at the end"
echo 7 >"$FAKE_DIR/volume"; : >"$FAKE_DIR/calls"
FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out13b" >"$work/run13b.log" 2>&1
check "the next run: exit 0" 0 $?
kept=$(cd "$FAKE_DIR/app/files" && ls -d bench-kept-* 2>/dev/null)
check "the next run: the results that never came back are kept on the phone" yes "$([ -s "$FAKE_DIR/app/files/$kept/results.json" ] && echo yes || echo no)"
check "the next run: says where they are kept" yes "$(grep -q "kept on the phone in files/$kept" "$work/out13b/bakeoff-proof.log" && echo yes || echo no)"
check "the next run: its own results, once back, are marked fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
brought_back "the next run" "$work/out13b"
if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
