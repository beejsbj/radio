#!/usr/bin/env bash
# Tests for app/proof/bakeoff-locked-proof.sh (T-347 item 5), against a stand-in phone: the wait for the benchmark
# ends at its cap, and Ctrl-C or a TERM stops the run at once and leaves no process behind. Before T-347 an orphaned
# `tee` and `sleep` kept the phone lock held after the script was gone.
#
#   bash app/proof/test-bakeoff-locked-proof.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
script="$here/bakeoff-locked-proof.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failed=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; failed=$((failed + 1)); fi; }

# The stand-in phone: locked, on Wi-Fi, volume 0, and a benchmark whose status is FAKE_BENCH_STATUS.
mkdir -p "$work/bin"
cat >"$work/bin/adb" <<'SH'
#!/usr/bin/env bash
[ "$1" = -s ] && shift 2
case "$*" in
  get-state) echo device ;;
  "shell settings get global low_power") echo "${FAKE_LOW_POWER-0}" ;;
  "install "*) echo installed >>"${FAKE_LOG:-/dev/null}" ;;
  "shell dumpsys window") echo "isKeyguardShowing=true" ;;
  "shell dumpsys power") echo "  mWakefulness=Asleep" ;;
  "shell dumpsys connectivity") echo "NetworkAgentInfo{ WIFI CONNECTED }" ;;
  "shell dumpsys battery") echo "  level: 80" ;;
  *"media_session volume --stream 3 --get"*) echo "volume is 0" ;;
  *"files/bench/status.txt"*) printf '12345 %s\nsamples.json\n' "${FAKE_BENCH_STATUS:-running round 1}" ;;
  "exec-out run-as"*) tar cf - -C "$(mktemp -d)" . ;;
  *) : ;;
esac
SH
chmod +x "$work/bin/adb"
# A cap on every run, so a broken stop can't hang the test.
export PATH="$work/bin:$PATH" ANDROID_SERIAL=fake BAKEOFF_POLL_S=1 BAKEOFF_MAX_WAIT_S=20
touch "$work/app.apk" "$work/spec.json"

# Processes still in the run's process group (the script's own, and anything it left behind).
left_in() { pgrep -g "$1" 2>/dev/null | wc -l | tr -d ' '; }
# Wait (at most 10 s) for the run to reach the wait loop.
wait_for_loop() { for _ in $(seq 1 100); do grep -q "waiting for it to finish" "$1" 2>/dev/null && return 0; sleep 0.1; done; return 1; }

# 1. A benchmark that finishes: exit 0.
FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out1" >"$work/run1.log" 2>&1
check "a finished benchmark: exit 0" 0 $?
check "a finished benchmark: the log file has the whole run" yes "$(grep -q "Radio's log" "$work/out1/bakeoff-proof.log" && echo yes || echo no)"

# 2. A benchmark that never finishes: the wait ends at its cap, and the pipe the output goes to closes.
start=$SECONDS
BAKEOFF_MAX_WAIT_S=2 bash "$script" "$work/app.apk" "$work/spec.json" "$work/out2" 2>&1 | cat >"$work/run2.log"
status=${PIPESTATUS[0]}
check "never finished: exit 6 at the cap" 6 "$status"
check "never finished: says it gave up" yes "$(grep -q "gave up after" "$work/run2.log" && echo yes || echo no)"
check "never finished: done within 15 s (no orphan holding the output)" yes "$( (( SECONDS - start < 15 )) && echo yes || echo no)"

# T-347 item 6: Battery Saver on stops the run before it installs anything; BATTERY_SAVER_OK=yes runs it anyway.
FAKE_LOW_POWER=1 FAKE_LOG="$work/installs5" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out5" >"$work/run5.log" 2>&1
check "Battery Saver on: exit 7" 7 $?
check "Battery Saver on: nothing installed" no "$([ -s "$work/installs5" ] && echo yes || echo no)"
check "Battery Saver on: says why" yes "$(grep -q "Battery Saver is on" "$work/run5.log" && echo yes || echo no)"
FAKE_LOW_POWER=1 BATTERY_SAVER_OK=yes FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out6" >"$work/run6.log" 2>&1
check "Battery Saver on, BATTERY_SAVER_OK=yes: runs" 0 $?
check "Battery Saver on, BATTERY_SAVER_OK=yes: the log marks it" yes "$(grep -q "not comparable" "$work/out6/bakeoff-proof.log" && echo yes || echo no)"

set -m # each run in its own process group, as a run under flock from a terminal is

# 3. Ctrl-C: SIGINT to the whole group.
bash "$script" "$work/app.apk" "$work/spec.json" "$work/out3" >"$work/run3.log" 2>&1 &
pid=$!
wait_for_loop "$work/run3.log"
check "Ctrl-C: the run reached the wait loop" yes "$(grep -q "waiting for it to finish" "$work/run3.log" && echo yes || echo no)"
kill -INT -- "-$pid"
wait "$pid"
check "Ctrl-C: exit 130" 130 $?
sleep 1
check "Ctrl-C: nothing left running" 0 "$(left_in "$pid")"

# 4. TERM to the script alone (a killed flock, a supervisor): its tee and sleep must not outlive it.
bash "$script" "$work/app.apk" "$work/spec.json" "$work/out4" >"$work/run4.log" 2>&1 &
pid=$!
wait_for_loop "$work/run4.log"
kill -TERM "$pid"
wait "$pid"
check "TERM to the script: exit 130" 130 $?
sleep 1
check "TERM to the script: nothing left running (no tee, no sleep)" 0 "$(left_in "$pid")"
check "TERM to the script: the log says it stopped" yes "$(grep -q "stopped by TERM" "$work/out4/bakeoff-proof.log" && echo yes || echo no)"
pkill -g "$pid" 2>/dev/null

if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
