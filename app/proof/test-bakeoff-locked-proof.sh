#!/usr/bin/env bash
# Tests for app/proof/bakeoff-locked-proof.sh (T-347 item 5), against a stand-in phone: the wait for the benchmark
# ends at its cap, and Ctrl-C or a TERM stops the run at once and leaves no process behind. Before T-347 an orphaned
# `tee` and `sleep` kept the phone lock held after the script was gone. PR #50 round 1: every exit after the run changed
# the phone stops the benchmark and puts the volume back, and Radio's log brings no other app's crash to bjslab.
#
#   bash app/proof/test-bakeoff-locked-proof.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
script="$here/bakeoff-locked-proof.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failed=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; failed=$((failed + 1)); fi; }

# The stand-in phone: locked, on Wi-Fi, media volume in $FAKE_DIR/volume, and a benchmark whose status is
# FAKE_BENCH_STATUS. Every command lands in $FAKE_DIR/calls; what the phone's shell gives back, in $STAND_IN_EGRESS.
mkdir -p "$work/bin" "$work/phone"
cat >"$work/bin/adb" <<'SH'
#!/usr/bin/env bash
# shellcheck source=app/proof/stand-in-phone.sh
source "$STAND_IN_PHONE"
[ "$1" = -s ] && shift 2
echo "$*" >>"$FAKE_DIR/calls"
case "$*" in
  get-state) echo device ;;
  "shell settings get global low_power") echo "${FAKE_LOW_POWER-0}" ;;
  "install "*) echo installed >>"${FAKE_LOG:-/dev/null}" ;;
  "shell dumpsys window") echo "isKeyguardShowing=true" ;;
  "shell dumpsys power") echo "  mWakefulness=Asleep" ;;
  "shell dumpsys connectivity") echo "NetworkAgentInfo{ WIFI CONNECTED }" ;;
  "shell dumpsys battery") echo "  level: 80" ;;
  *"media_session volume --stream 3 --get"*) echo "volume is $(cat "$FAKE_DIR/volume")" ;;
  *"media_session volume --stream 3 --set"*) echo "${@: -1}" >"$FAKE_DIR/volume" ;;
  *"logcat -d"*) stand_in_phone "$@" ;;
  *"files/bench/status.txt"*) printf '12345 %s\nsamples.json\n' "${FAKE_BENCH_STATUS:-running round 1}" ;;
  "exec-out run-as"*) tar cf - -C "$(mktemp -d)" . ;;
  *) : ;;
esac
SH
chmod +x "$work/bin/adb"
# A cap on every run, so a broken stop can't hang the test.
export PATH="$work/bin:$PATH" ANDROID_SERIAL=fake BAKEOFF_POLL_S=1 BAKEOFF_MAX_WAIT_S=20
export STAND_IN_PHONE="$here/stand-in-phone.sh" STAND_IN_EGRESS="$work/phone/egress" FAKE_DIR="$work/phone"
touch "$work/app.apk" "$work/spec.json"

# A fresh phone for each run: media volume 7, no commands yet, nothing given back.
fresh() { echo 7 >"$FAKE_DIR/volume"; : >"$FAKE_DIR/calls"; : >"$STAND_IN_EGRESS"; }
# The phone as the run left it: the volume it found, and the benchmark stopped.
left_quiet() { # name
  check "$1: the media volume is back to what was found" 7 "$(cat "$FAKE_DIR/volume")"
  check "$1: the benchmark was stopped on the phone" 1 "$(grep -c 'am stopservice -n dev.burooj.cockpitradio/.voice.VoiceBenchmarkService' "$FAKE_DIR/calls")"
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
check "Radio's log: nothing of another app left the phone" 0 "$(grep -c 'messenger\|look-alike\|cockpitradio\.other' "$STAND_IN_EGRESS")"

# 2. A benchmark that never finishes: the wait ends at its cap, and the pipe the output goes to closes.
fresh
start=$SECONDS
BAKEOFF_MAX_WAIT_S=2 bash "$script" "$work/app.apk" "$work/spec.json" "$work/out2" 2>&1 | cat >"$work/run2.log"
status=${PIPESTATUS[0]}
check "never finished: exit 6 at the cap" 6 "$status"
check "never finished: says it gave up" yes "$(grep -q "gave up after" "$work/run2.log" && echo yes || echo no)"
check "never finished: done within 15 s (no orphan holding the output)" yes "$( (( SECONDS - start < 15 )) && echo yes || echo no)"
left_quiet "never finished"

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
pkill -g "$pid" 2>/dev/null

if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
