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
# started, writes files/bench/samples.jsonl, and files/bench/results.json only once it is done (as VoiceBenchmarkService). FAKE_HANG (a regex on the command) makes that adb call never answer,
# as a stalled link does: it waits on a child of its own. FAKE_HANG_AFTER_STOP=1 hangs it only after the stop was sent;
# FAKE_ESCAPE=1 makes it also start a child that leaves its tree at once (its parent exits), holding the call's output;
# FAKE_STUBBORN=1 makes the hung call, and its child, ignore TERM; otherwise a TERM it gets lands in $FAKE_DIR/signals
# (a shell can't trap a signal it started with ignored).
# Every command lands in $FAKE_DIR/calls; what the phone's shell gives back, in $STAND_IN_EGRESS.
mkdir -p "$work/bin" "$work/clock-bin" "$work/phone/app/files"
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
    if [ -n "${FAKE_ESCAPE:-}" ]; then
      (sleep "4343.${FAKE_SLEEP#*.}" & echo $! >"$FAKE_DIR/escaped.pid") # leaves the tree, holding the output
    fi
    : >"$FAKE_DIR/hanging"
    sleep "$FAKE_SLEEP" & wait $!
  fi
fi
# FAKE_SERVER=1: like a real adb client, the first call starts a server that outlives the run, with the client's
# open files (a lock's fd among them) unless they were closed first.
if [ -n "${FAKE_SERVER:-}" ] && ! kill -0 "$(cat "$FAKE_DIR/server.pid" 2>/dev/null)" 2>/dev/null; then
  sleep "4343.${FAKE_SLEEP#*.}" </dev/null >/dev/null 2>&1 & echo $! >"$FAKE_DIR/server.pid"
fi
pkg=dev.burooj.cockpitradio
bench=$FAKE_DIR/app/files/bench
ticks=0
if [ -n "${FAKE_POLL_CLOCK:-}" ]; then
  ticks=$(wc -l <"$FAKE_DIR/poll-ticks")
fi
# Link changes begin only once synthesis has written its first sample. At tick 5 the test phone comes back and
# reports a terminal state so a runner without the disconnect limit still exits and the assertions can fail.
if [ -n "${FAKE_LINK:-}" ] && [ -s "$bench/samples.jsonl" ] && (( ticks < 5 )); then
  if [[ $* == get-state && $ticks -eq 1 && -n ${FAKE_OFFLINE_END:-} ]]; then
    # The worker finishes writing while ADB is still offline, before the third failed poll.
    printf '{"sample": 2}\n' >>"$bench/samples.jsonl"
    printf '12345 %s\n' "$FAKE_OFFLINE_END" >"$bench/status.txt"
    if [ "$FAKE_OFFLINE_END" = done ]; then echo '{"rounds": 1}' >"$bench/results.json"; fi
    case $FAKE_OFFLINE_END in done|failed) : >"$bench/$FAKE_OFFLINE_END" ;; esac
    : >"$bench/ended"
  fi
  if [[ $FAKE_LINK == cleanup && $* == get-state ]] && (( $(grep -c '^get-state$' "$FAKE_DIR/calls") >= 5 )); then
    : >"$FAKE_DIR/reconnected"
  fi
  if [[ ! -e $FAKE_DIR/reconnected && ! ( $FAKE_LINK == transient && $ticks -eq 2 ) ]]; then
    if [[ $* == get-state ]]; then echo offline; exit 0; fi
    if [[ $FAKE_LINK == empty && $* == *files/bench/status.txt* ]]; then exit 0; fi
    echo 'adb: device offline' >&2
    exit 1
  fi
fi
case "$*" in
  get-state) echo device ;;
  "shell settings get global low_power") echo "${FAKE_LOW_POWER-0}" ;;
  "install "*) echo installed >>"${FAKE_LOG:-/dev/null}" ;;
  *"dumpsys window"*|*"dumpsys power"*|*"dumpsys connectivity"*|*"dumpsys battery"*) stand_in_phone "$@" ;;
  *"media_session volume --stream 3 --get"*) echo "volume is $(cat "$FAKE_DIR/volume")" ;;
  # FAKE_VOLUME_FLAKY=1: the first set after the stop doesn't take, as a set the phone dropped.
  *"media_session volume --stream 3 --set"*)
    if [ -n "${FAKE_VOLUME_FLAKY:-}" ] && grep -q 'am stopservice' "$FAKE_DIR/calls" && [ ! -e "$FAKE_DIR/flaked" ]; then
      : >"$FAKE_DIR/flaked"
    else echo "${@: -1}" >"$FAKE_DIR/volume"; fi ;;
  *"logcat -d"*) stand_in_phone "$@" ;;
  *"files/bench/status.txt"*)
    if [[ -e $FAKE_DIR/reconnected ]]; then
      case ${FAKE_RECONNECT_READ:-} in
        lost) printf 'done\n12345 done\n'; exit 1 ;;
        missing) exit 0 ;;
      esac
    fi
    if [ -n "${FAKE_LINK:-}" ] && (( ticks >= 5 )); then
      printf '12345 done\n' >"$bench/status.txt"
      echo '{"rounds": 1}' >"$bench/results.json"
      : >"$bench/done"; : >"$bench/ended"
    elif [[ ${FAKE_BENCH_STATUS:-} == stopped ]] && (( ticks >= 5 )); then
      # An exit for runners that never look at ended. There is no failed marker during the actual test window.
      printf '12345 failed\n' >"$bench/status.txt"
      : >"$bench/failed"
    fi
    (cd "$FAKE_DIR/app" && eval "${2#run-as $pkg }") ;;
  *"test -e files/bench/ended"*)
    if [ "${FAKE_DELAY_ENDED:-}" = 1 ] && [ -e "$FAKE_DIR/ended_checked" ]; then
      : >"$FAKE_DIR/app/files/bench/ended"
    fi
    : >"$FAKE_DIR/ended_checked"
    test -e "$FAKE_DIR/app/files/bench/ended" ;;
  *"mv files/bench"*) (cd "$FAKE_DIR/app" && eval "${2#run-as $pkg }") 2>&1 ;; # older adb merges stderr
  "shell run-as $pkg cp /data/"*) : ;;
  "shell run-as $pkg "*) (cd "$FAKE_DIR/app" && eval "${2#run-as $pkg }") ;;
  "exec-out run-as $pkg "*)
    case ${FAKE_PULL_TRUNCATED:-} in
      header) (cd "$FAKE_DIR/app" && tar cf - -C files/bench . | dd bs=512 count=1 2>/dev/null); exit 0 ;;
      archive) (cd "$FAKE_DIR/app" && tar cf - -C files/bench .); exit 0 ;; # cut just before the receipt
    esac
    (cd "$FAKE_DIR/app" && "${@:4}") || exit $?
    # Even an extractable tar stream can come from a failed transfer. The sender must succeed too.
    [ -z "${FAKE_PULL_FAIL:-}" ] ;;
  *"am start-foreground-service"*)
    mkdir -p "$FAKE_DIR/app/files/bench" && echo '{"sample": 1}' >"$FAKE_DIR/app/files/bench/samples.jsonl"
    printf '12345 %s\n' "${FAKE_BENCH_STATUS:-round 1/5 fake: reply 1/10}" >"$bench/status.txt"
    case ${FAKE_BENCH_STATUS:-} in
      failed) : >"$bench/failed"; : >"$bench/ended" ;;
      done)
        [ -n "${FAKE_NO_RESULT:-}" ] || echo '{"rounds": 1}' >"$bench/results.json"
        : >"$bench/done"
        [ "${FAKE_DELAY_ENDED:-}" = 1 ] || [ -n "${FAKE_WORKER_LINGERS:-}" ] || : >"$bench/ended" ;;
      stopped) : >"$bench/ended" ;;
    esac ;;
  # The stop ends the benchmark's worker, which then writes files/bench/ended; with FAKE_WORKER_LINGERS=1 it goes on
  # writing (blocking synthesis that a cancelled scope doesn't interrupt).
  *"am stopservice"*)
    [ -z "${FAKE_OFFLINE_END:-}" ] || exit 1 # the service already ended while disconnected
    if [ -n "${FAKE_STOP_RACE:-}" ]; then
      # A different stop landed after our status read. Transport success isn't stop confirmation.
      printf '12345 stopped\n' >"$bench/status.txt"; : >"$bench/ended"
    fi
    [ -n "${FAKE_WORKER_LINGERS:-}" ] || { [ -d "$bench" ] && : >"$bench/ended"; }
    # Run the remote shell command with our stand-in am. The transport has its own exit status.
    bash -c "${*:2}" || exit $?
    exit "${FAKE_STOP_TRANSPORT:-0}" ;;
  # The benchmark's service is listed until it is stopped.
  *"dumpsys activity services"*) grep -q 'am stopservice' "$FAKE_DIR/calls" || echo "  * ServiceRecord{1 u0 dev.burooj.cockpitradio/.voice.VoiceBenchmarkService}" ;;
  *) : ;;
esac
SH
cat >"$work/clock-bin/sleep" <<'SH'
#!/usr/bin/env bash
case $1 in
  41) echo tick >>"$FAKE_DIR/poll-ticks"; exit ;;
  1|5) exit ;; # worker-marker retries and the initial wait; leave the adb watchdog sleeps real
esac
exec /bin/sleep "$@"
SH
cat >"$work/bin/am" <<'SH'
#!/usr/bin/env bash
if [ -n "${FAKE_STOP_RACE:-}" ]; then echo 'Service not stopped: was not running.' >&2
else echo 'Service stopped' >&2; fi
exit "${FAKE_AM_EXIT:-0}"
SH
chmod +x "$work/bin/adb" "$work/bin/am" "$work/clock-bin/sleep"
# A cap on every run, so a broken stop can't hang the test.
export PATH="$work/bin:$PATH" ANDROID_SERIAL=fake BAKEOFF_POLL_S=1 BAKEOFF_MAX_WAIT_S=20 BAKEOFF_STOP_WAIT_S=2
# A run that ends as it should takes about 5 to 15 s here; one that hangs is killed at 60 s. A check that a run ended
# "in time" allows 40 s, so a loaded machine (Sonnet saw 22 s at load average 30) doesn't fail it, and a hang still does.
within=40
# The hung adb's child sleeps for a length of its own, so the checks see only this test's processes.
export FAKE_SLEEP=4242.$$
export STAND_IN_PHONE="$here/stand-in-phone.sh" STAND_IN_EGRESS="$work/phone/egress" FAKE_DIR="$work/phone"
touch "$work/app.apk" "$work/spec.json"
# shellcheck source=app/proof/stand-in-phone.sh
source "$here/stand-in-phone.sh"

# A fresh phone for each run: media volume 7, no commands yet, nothing given back.
fresh() {
  echo 7 >"$FAKE_DIR/volume"; : >"$FAKE_DIR/calls"; : >"$FAKE_DIR/signals"; : >"$STAND_IN_EGRESS"
  : >"$FAKE_DIR/poll-ticks"
  rm -f "$FAKE_DIR/hanging" "$FAKE_DIR/flaked" "$FAKE_DIR/ended_checked" "$FAKE_DIR/reconnected"
  rm -rf "$FAKE_DIR/app/files"; mkdir -p "$FAKE_DIR/app/files"
}
# The phone as the run left it: the volume it found, and the benchmark stopped.
left_quiet() { # name
  check "$1: the media volume is back to what was found" 7 "$(cat "$FAKE_DIR/volume")"
  check "$1: the benchmark was stopped on the phone" 1 "$(grep -c 'am stopservice -n dev.burooj.cockpitradio/.voice.VoiceBenchmarkService' "$FAKE_DIR/calls")"
}
# The results so far came back to bjslab (the next run clears them on the phone).
brought_back() { # name out-dir
  check "$1: the results so far came back" yes "$([ -s "$2/samples.jsonl" ] && echo yes || echo no)"
}

# Processes still in the run's process group (the script's own, and anything it left behind).
left_in() { pgrep -g "$1" 2>/dev/null | wc -l | tr -d ' '; }
# Wait (at most 10 s) for the run to reach the wait loop.
wait_for_loop() { for _ in $(seq 1 100); do grep -q "waiting for it to finish" "$1" 2>/dev/null && return 0; sleep 0.1; done; return 1; }

report() {
  if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
}

# A run in its own group with fd 9 on the lock, given up at $1 s (its group killed then: a failure). What is still
# running, and what holds the lock, is read before that kill. With hung_hup set, the group gets a HUP once the run is
# in its wait.
# hung_signal ("TERM", "HUP -", "INT -": a trailing "-" sends it to the group) is sent once the run's log shows
# hung_after (default: the wait).
hung_hup=""; hung_signal=""; hung_after="waiting for it to finish"; hung_again=""
hung_run() { # seconds-allowed out-dir [env...]
  local allowed=$1 dir=$2 pid start=$SECONDS sig
  shift 2
  env "$@" bash "$script" "$work/app.apk" "$work/spec.json" "$dir" >"$dir.log" 2>&1 9>"$work/lock" &
  pid=$!
  if [ -n "$hung_hup" ]; then wait_for_loop "$dir.log" && kill -HUP -- "-$pid"; fi
  if [ -n "$hung_signal" ]; then
    for _ in $(seq 1 200); do grep -q "$hung_after" "$dir.log" 2>/dev/null && break; sleep 0.1; done
    sleep 1
    sig=${hung_signal% -}
    if [ "$sig" != "$hung_signal" ]; then kill -"$sig" -- "-$pid"; else kill -"$sig" "$pid"; fi
  fi
  if [ -n "$hung_again" ]; then # a second signal, once an adb call hangs
    for _ in $(seq 1 200); do [ -e "$FAKE_DIR/hanging" ] && break; sleep 0.1; done
    sleep 0.5
    sig=${hung_again% -}
    if [ "$sig" != "$hung_again" ]; then kill -"$sig" -- "-$pid"; else kill -"$sig" "$pid"; fi
  fi
  while kill -0 "$pid" 2>/dev/null && (( SECONDS - start < allowed )); do sleep 0.2; done
  sleep 0.5
  hung_procs=$(pgrep -f "sleep $FAKE_SLEEP|$work/bin/adb" 2>/dev/null | wc -l | tr -d ' ')
  hung_lock=$(lsof -t "$work/lock" 2>/dev/null | tr '\n' ' ')
  if kill -0 "$pid" 2>/dev/null; then
    kill -KILL -- "-$pid" 2>/dev/null; wait "$pid" 2>/dev/null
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
clock=("PATH=$work/clock-bin:$PATH" FAKE_POLL_CLOCK=1 BAKEOFF_POLL_S=41 BAKEOFF_MAX_WAIT_S=3600)

keeps_on_next_run() {
  local name=$1 dir=$2
  cp "$FAKE_DIR/app/files/bench/samples.jsonl" "$dir/expected-samples"
  : >"$FAKE_DIR/calls"
  hung_run 60 "$dir-next" "${caps[@]}" "${clock[@]}" FAKE_BENCH_STATUS=done
  check "$name: next run exits 0" 0 "$hung_status"
  set -- "$FAKE_DIR/app/files"/bench-kept-*/samples.jsonl
  check "$name: next run keeps the original samples whole" yes "$(cmp -s "$1" "$dir/expected-samples" && echo yes || echo no)"
  check "$name: next complete copy is marked fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
}

reconnect_cases() {
  local state dir name fixture
  for state in stopped lost missing raced transport "done" failed; do
    fresh
    name="offline $state"; dir="$work/reconnect-$state"
    fixture=(FAKE_OFFLINE_END="$state")
    case $state in
      lost|missing) fixture=(FAKE_RECONNECT_READ="$state") ;;
      raced) fixture=(FAKE_STOP_RACE=1 FAKE_AM_EXIT=255) ;;
      transport) fixture=(FAKE_AM_EXIT=255 FAKE_STOP_TRANSPORT=255) ;;
    esac
    hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_LINK=cleanup "${fixture[@]}"
    check "$name: exit 9" 9 "$hung_status"
    check "$name: waits two poll intervals" 2 "$(wc -l <"$FAKE_DIR/poll-ticks" | tr -d ' ')"
    left_quiet "$name"
    check "$name: copied the available samples whole" yes "$(cmp -s "$dir/samples.jsonl" "$FAKE_DIR/app/files/bench/samples.jsonl" && echo yes || echo no)"
    check "$name: no incomplete transfer marker" no "$([ -e "$dir/PULL-CUT-OFF" ] && echo yes || echo no)"
    nothing_left "$name"
    case $state in
      stopped|lost|missing|raced|transport)
        check "$name: leaves the interrupted folder unmarked" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
        check "$name: reports the folder will be kept" yes "$(grep -q 'the next run .*keeps' "$dir/bakeoff-proof.log" && echo yes || echo no)"
        keeps_on_next_run "$name" "$dir"
        ;;
      done|failed)
        check "$name: marks the terminal snapshot fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
        ;;
    esac
  done
}

truncated_pull_cases() {
  local path dir name exit_code fixture
  for path in cleanup main archive missing-result; do
    fresh
    name="zero-exit truncated $path pull"; dir="$work/truncated-$path"
    case $path in
      cleanup) fixture=(FAKE_LINK=cleanup FAKE_PULL_TRUNCATED=header); exit_code=9 ;;
      main) fixture=(FAKE_BENCH_STATUS=done FAKE_PULL_TRUNCATED=header); exit_code=8 ;;
      archive) fixture=(FAKE_BENCH_STATUS=done FAKE_PULL_TRUNCATED=archive); exit_code=8 ;;
      missing-result)
        name="done without results"
        # An old local result can't vouch for a new worker's incomplete folder.
        mkdir -p "$dir"; echo '{"rounds": 99}' >"$dir/results.json"
        fixture=(FAKE_BENCH_STATUS=done FAKE_NO_RESULT=1); exit_code=8 ;;
    esac
    hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" "${fixture[@]}"
    check "$name: exit $exit_code" "$exit_code" "$hung_status"
    left_quiet "$name"
    check "$name: still marked cut off" yes "$([ -s "$dir/PULL-CUT-OFF" ] && echo yes || echo no)"
    check "$name: the phone folder is unmarked" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
    check "$name: reports how to retry the pull" yes "$(grep -q 'To fetch them: adb -s fake exec-out run-as' "$dir/bakeoff-proof.log" && echo yes || echo no)"
    nothing_left "$name"
    keeps_on_next_run "$name" "$dir"
  done
}

# T-372 counts polls and elapsed poll intervals with a synthetic clock, independently of host load. Exit codes and
# marker assertions also cover cleanup. The outer watchdog stays on real time so a broken test still terminates.
polling_cases() {
  local name dir
  fresh
  name="persistent disconnect"; dir="$work/out26"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_LINK=offline
  check "$name: exit 9" 9 "$hung_status"
  check "$name: stops on the third failed poll" 3 "$(grep -c 'files/bench/status.txt' "$FAKE_DIR/calls")"
  check "$name: waits two poll intervals" 2 "$(wc -l <"$FAKE_DIR/poll-ticks" | tr -d ' ')"
  check "$name: no worker-marker wait or pull on the lost link" 0 "$(grep -Ec 'test -e files/bench/ended|exec-out run-as' "$FAKE_DIR/calls")"
  check "$name: says volume restoration is unavailable" yes "$(grep -q 'media volume could not be restored to 7' "$dir/bakeoff-proof.log" && echo yes || echo no)"
  check "$name: says where and how to fetch the retained samples" yes "$(grep -q 'To fetch them: adb -s fake exec-out run-as .* -C files/bench ' "$dir/bakeoff-proof.log" && echo yes || echo no)"
  check "$name: the original folder is still unfinished" yes "$([ -s "$FAKE_DIR/app/files/bench/samples.jsonl" ] && [ ! -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
  nothing_left "$name"
  keeps_on_next_run "$name" "$dir"

  fresh
  name="empty offline reports"; dir="$work/empty"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_LINK=empty
  check "$name: exit 9" 9 "$hung_status"
  check "$name: waits two poll intervals" 2 "$(wc -l <"$FAKE_DIR/poll-ticks" | tr -d ' ')"
  nothing_left "$name"

  fresh
  name="failed worker"; dir="$work/failed"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_BENCH_STATUS=failed
  check "$name: exit 11 despite a complete pull" 11 "$hung_status"
  check "$name: the diagnostic folder came back" yes "$([ -e "$dir/failed" ] && [ ! -e "$dir/PULL-CUT-OFF" ] && echo yes || echo no)"
  check "$name: marked the complete copy fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
  left_quiet "$name"
  nothing_left "$name"

  fresh
  name="transient disconnects"; dir="$work/out27"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_LINK=transient
  check "$name: exit 0 after a successful poll resets the streak" 0 "$hung_status"
  check "$name: reached the sixth and final poll" 6 "$(grep -c 'files/bench/status.txt' "$FAKE_DIR/calls")"
  left_quiet "$name"
  brought_back "$name" "$dir"
  check "$name: copied this run's result" yes "$(cmp -s "$dir/results.json" "$FAKE_DIR/app/files/bench/results.json" && echo yes || echo no)"
  check "$name: marked fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"

  fresh
  name="reconnect during cleanup"; dir="$work/out28"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_LINK=cleanup FAKE_AM_EXIT=255
  check "$name: exit 9, the benchmark was interrupted" 9 "$hung_status"
  left_quiet "$name"
  brought_back "$name" "$dir"
  check "$name: stopped the worker before marking the retrieved snapshot fetched" yes \
    "$(awk '/am stopservice/ {s=NR} /test -e files\/bench\/ended/ {e=NR} /exec-out run-as/ {p=NR} /touch files\/bench\/\.pulled/ {m=NR} END {print (s && s<e && e<p && p<m) ? "yes" : "no"}' "$FAKE_DIR/calls")"

  fresh
  name="reconnect with an interrupted pull"; dir="$work/out29"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_LINK=cleanup FAKE_PULL_FAIL=1
  check "$name: exit 9" 9 "$hung_status"
  left_quiet "$name"
  brought_back "$name" "$dir"
  check "$name: still marked cut off" yes "$([ -f "$dir/PULL-CUT-OFF" ] && echo yes || echo no)"
  check "$name: the phone folder is unmarked" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
  keeps_on_next_run "$name" "$dir"

  fresh
  name="externally stopped worker"; dir="$work/out30"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_BENCH_STATUS=stopped
  check "$name: exit 10" 10 "$hung_status"
  check "$name: ended on the first poll" 1 "$(grep -c 'files/bench/status.txt' "$FAKE_DIR/calls")"
  check "$name: no poll interval elapsed" 0 "$(wc -l <"$FAKE_DIR/poll-ticks" | tr -d ' ')"
  left_quiet "$name"
  brought_back "$name" "$dir"
  check "$name: left the interrupted folder unmarked" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
  : >"$FAKE_DIR/calls"
  hung_run 60 "$work/out30b" "${caps[@]}" "${clock[@]}" FAKE_BENCH_STATUS=done
  check "$name: next run exits 0" 0 "$hung_status"
  check "$name: next run keeps the interrupted samples" yes \
    "$(compgen -G "$FAKE_DIR/app/files/bench-kept-*/samples.jsonl" >/dev/null && echo yes || echo no)"

  fresh
  name="finished without an ended marker"; dir="$work/out31"
  hung_run 60 "$dir" "${caps[@]}" "${clock[@]}" FAKE_BENCH_STATUS=done FAKE_WORKER_LINGERS=1
  check "$name: exit 0" 0 "$hung_status"
  brought_back "$name" "$dir"
  check "$name: leaves the snapshot unmarked" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
  check "$name: only the four pre-pull checks" 4 "$(grep -c 'test -e files/bench/ended' "$FAKE_DIR/calls")"
}

if [[ ${1:-} == --polling || ${1:-} == --reconnect ]]; then
  set -m
  if [[ $1 == --polling ]]; then polling_cases; fi
  reconnect_cases
  truncated_pull_cases
  report
  exit
fi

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
check "never finished: done within its bound (no orphan holding the output)" yes "$( (( SECONDS - start < within )) && echo yes || echo no)"
left_quiet "never finished"
# Round 4 (Codex): a benchmark still running when the cap fires is stopped before its results are taken and marked
# fetched; a copy taken first would miss what it writes after, and the next run would clear that as fetched.
check "never finished: stopped before its results are taken" yes "$(awk '/am stopservice/ && !s {s = NR} /exec-out run-as/ && !p {p = NR} END {print (s && p && s < p) ? "yes" : "no"}' "$FAKE_DIR/calls")"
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
kill -TERM -- "-$pid" 2>/dev/null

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
kill -TERM -- "-$pid" 2>/dev/null

# PR #50 round 3: an adb that never answers during the cleanup. Each call the cleanup makes has a time limit
# (BAKEOFF_ADB_CAP_S, 10 s; BAKEOFF_PULL_CAP_S, 120 s for the results), and when it fires the call and everything it
# started is gone, so nothing is left holding the phone lock (fd 9 here, as flock's). Before round 3 the cleanup
# ignored TERM and so did every adb it started: the caps never fired, and the run hung with the lock held.
# 9. The stop never answers (a finished benchmark): the cap fires, the rest of the cleanup still runs, exit 0.
fresh
hung_run 60 "$work/out9" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='am stopservice'
check "stop hangs: exit 0, the run's own" 0 "$hung_status"
check "stop hangs: the cleanup ends within its caps" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
check "stop hangs: says the stop didn't go through" yes "$(grep -q "could not stop the benchmark service" "$work/out9/bakeoff-proof.log" && echo yes || echo no)"
check "stop hangs: the volume is still put back" 7 "$(cat "$FAKE_DIR/volume")"
check "stop hangs: the hung adb was asked to stop (TERM) before anything was killed" 1 "$(grep -c 'TERM: shell am stopservice' "$FAKE_DIR/signals")"
nothing_left "stop hangs"

# 10. The check that the benchmark left the phone's list never answers.
fresh
hung_run 60 "$work/out10" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='dumpsys activity services' FAKE_HANG_AFTER_STOP=1
check "dump hangs: exit 0" 0 "$hung_status"
check "dump hangs: the cleanup ends within its caps" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
check "dump hangs: says it couldn't tell" yes "$(grep -q "could not tell whether the benchmark service is gone" "$work/out10/bakeoff-proof.log" && echo yes || echo no)"
nothing_left "dump hangs"

# 11. Putting the volume back never answers, and the adb doesn't stop on TERM.
fresh
hung_run 60 "$work/out11" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='volume --stream 3 --set [1-9]' FAKE_STUBBORN=1
check "volume hangs: exit 0" 0 "$hung_status"
check "volume hangs: the cleanup ends within its caps" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
check "volume hangs: says the volume is not back" yes "$(grep -q "media volume is NOT back to 7" "$work/out11/bakeoff-proof.log" && echo yes || echo no)"
nothing_left "volume hangs"

# 12. A HUP in the wait, then the results pull never answers: exit 130, and the results are kept on the phone, where
# the next run leaves them, with the command to fetch them.
fresh
hung_hup=1 hung_run 60 "$work/out12" "${caps[@]}" FAKE_HANG='exec-out run-as'
check "pull hangs after a HUP: exit 130" 130 "$hung_status"
check "pull hangs after a HUP: the cleanup ends within its caps" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
check "pull hangs after a HUP: says where the results are, and how to fetch them" yes "$(grep -q "they stay on the phone in files/bench.*To fetch them: adb -s fake exec-out run-as dev.burooj.cockpitradio tar cf - -C files/bench " "$work/out12/bakeoff-proof.log" && echo yes || echo no)"
check "pull hangs after a HUP: what arrived is marked incomplete" yes "$([ -s "$work/out12/PULL-CUT-OFF" ] && echo yes || echo no)"
check "pull hangs after a HUP: the results are still on the phone" yes "$([ -s "$FAKE_DIR/app/files/bench/samples.jsonl" ] && echo yes || echo no)"
left_quiet "pull hangs after a HUP"
nothing_left "pull hangs after a HUP"

# 13. A finished benchmark whose results never come back: exit 8, not 0. The next run keeps them on the phone, in a
# folder of their own, and says so; its own results, once back, are marked fetched, so the run after clears them.
fresh
hung_run 60 "$work/out13" "${caps[@]}" FAKE_BENCH_STATUS="done" FAKE_HANG='exec-out run-as'
check "pull hangs at the end: exit 8, results not back" 8 "$hung_status"
check "pull hangs at the end: the cleanup ends within its caps" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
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
# Round 4. 14. A status poll in the wait never answers: the wait still ends at its cap (exit 6), and the cleanup runs.
fresh
hung_run 60 "$work/out14" "${caps[@]}" BAKEOFF_MAX_WAIT_S=5 FAKE_HANG='files/bench/status.txt'
check "poll hangs: exit 6, the wait's cap" 6 "$hung_status"
check "poll hangs: the run ends within its caps" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
check "poll hangs: the log says it gave up" yes "$(grep -q "gave up after" "$work/out14/bakeoff-proof.log" && echo yes || echo no)"
left_quiet "poll hangs"
nothing_left "poll hangs"

# 15. A run stopped before the benchmark finished (no results.json yet), whose pull is cut off: the next run keeps its
# samples, and says how to fetch them.
fresh
hung_hup=1 hung_run 60 "$work/out15" "${caps[@]}" FAKE_HANG='exec-out run-as'
check "stopped mid-benchmark, pull cut: exit 130" 130 "$hung_status"
check "stopped mid-benchmark, pull cut: no results.json on the phone yet" no "$([ -e "$FAKE_DIR/app/files/bench/results.json" ] && echo yes || echo no)"
echo 7 >"$FAKE_DIR/volume"; : >"$FAKE_DIR/calls"
FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out15b" >"$work/run15b.log" 2>&1
check "the run after it: exit 0" 0 $?
kept=$(cd "$FAKE_DIR/app/files" && ls -d bench-kept-* 2>/dev/null)
check "the run after it: the stopped run's samples are kept on the phone" yes "$([ -n "$kept" ] && [ -s "$FAKE_DIR/app/files/$kept/samples.jsonl" ] && echo yes || echo no)"
check "the run after it: says how to fetch them" yes "$(grep -q "To fetch them: adb -s fake exec-out run-as dev.burooj.cockpitradio tar cf - -C files/$kept " "$work/out15b/bakeoff-proof.log" && echo yes || echo no)"

# 16. The run's own pull at the end never answers, and a stop comes in the middle of it: TERM to the script, HUP to the
# group, INT to the group. Each stops the service, puts the volume back, and leaves nothing running or holding the lock.
for how in "TERM" "HUP -" "INT -"; do
  if [ "$how" = "INT -" ] && [ "$(bash -c 'trap "echo trapped" INT; kill -INT $$; sleep 1')" != trapped ]; then
    echo "SKIP $how during a stalled pull: SIGINT is ignored in this shell (started with & and no job control)"; continue
  fi
  fresh
  hung_signal=$how hung_after="bring the results back" hung_run 60 "$work/out16" BAKEOFF_ADB_CAP_S=2 BAKEOFF_PULL_CAP_S=60 \
    FAKE_BENCH_STATUS="done" FAKE_HANG='exec-out run-as'
  check "$how during a stalled pull: exit 130" 130 "$hung_status"
  check "$how during a stalled pull: the cleanup ends at once, not at the pull's cap" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
  check "$how during a stalled pull: the log says it stopped" yes "$(grep -q "stopped by ${how% -}" "$work/out16/bakeoff-proof.log" && echo yes || echo no)"
  left_quiet "$how during a stalled pull"
  nothing_left "$how during a stalled pull"
  # T-364: the pull the stop cut is marked as cut, and the log says where the results are and how to fetch them.
  check "$how during a stalled pull: what arrived is marked as cut off" yes "$([ -e "$work/out16/PULL-CUT-OFF" ] && echo yes || echo no)"
  check "$how during a stalled pull: says how to fetch them" yes "$(grep -q "To fetch them: adb -s fake exec-out run-as dev.burooj.cockpitradio tar cf - -C files/bench " "$work/out16/bakeoff-proof.log" && echo yes || echo no)"
done

# 17. The adb server a run starts outlives the run; it must not hold the phone lock (it would keep it held for good).
fresh
FAKE_SERVER=1 hung_run 60 "$work/out17" FAKE_BENCH_STATUS="done"
check "an adb server started by the run: exit 0" 0 "$hung_status"
check "an adb server started by the run: it is still running" yes "$(kill -0 "$(cat "$FAKE_DIR/server.pid" 2>/dev/null)" 2>/dev/null && echo yes || echo no)"
check "an adb server started by the run: it doesn't hold the phone lock" "" "$hung_lock"
kill "$(cat "$FAKE_DIR/server.pid" 2>/dev/null)" 2>/dev/null; rm -f "$FAKE_DIR/server.pid"

# 18. A child of the stalled pull that left the tree (a daemon, say) still holds the log's FIFO: the cleanup must not
# wait for the log's tee to see its end, which never comes while that child lives.
fresh
hung_signal="TERM" hung_after="bring the results back" hung_run 60 "$work/out18" BAKEOFF_ADB_CAP_S=2 \
  BAKEOFF_PULL_CAP_S=60 FAKE_BENCH_STATUS="done" FAKE_HANG='exec-out run-as' FAKE_ESCAPE=1
check "a pull's child outside the tree holds the log: exit 130" 130 "$hung_status"
check "a pull's child outside the tree holds the log: the cleanup ends at once" yes "$( (( hung_took < within )) && echo yes || echo "no ($hung_took s)")"
check "a pull's child outside the tree holds the log: the log says it stopped" yes "$(grep -q "stopped by TERM" "$work/out18/bakeoff-proof.log" && echo yes || echo no)"
left_quiet "a pull's child outside the tree holds the log"
kill "$(cat "$FAKE_DIR/escaped.pid" 2>/dev/null)" 2>/dev/null

# T-364 1. A second Ctrl-C while the cleanup's volume read-back is stalled: the read's adb must not outlive the run.
fresh
INT_OK=$(bash -c 'trap "echo trapped" INT; kill -INT $$; sleep 1')
if [ "$INT_OK" != trapped ]; then
  echo "SKIP a second Ctrl-C in the cleanup: SIGINT is ignored in this shell (started with & and no job control)"
else
  hung_signal="INT -" hung_again="INT -" hung_run 60 "$work/out19" "${caps[@]}" FAKE_HANG='volume --stream 3 --get' \
    FAKE_HANG_AFTER_STOP=1
  check "a second Ctrl-C in the cleanup: exit 130" 130 "$hung_status"
  nothing_left "a second Ctrl-C in the cleanup"
fi

# T-364 2. The stop doesn't end the benchmark's worker at once: what comes back isn't marked fetched until the worker
# has ended, and the next run keeps the folder.
fresh
hung_hup=1 hung_run 60 "$work/out20" "${caps[@]}" BAKEOFF_STOP_WAIT_S=2 FAKE_WORKER_LINGERS=1
check "a worker that outlives the stop: exit 130" 130 "$hung_status"
check "a worker that outlives the stop: honors the 2 s wait, within 30 s including setup and cleanup" yes \
  "$( (( hung_took < 30 )) && echo yes || echo "no ($hung_took s)")"
check "a worker that outlives the stop: one initial ended check and two retries" 3 \
  "$(grep -c 'test -e files/bench/ended' "$FAKE_DIR/calls")"
check "a worker that outlives the stop: the results so far came back" yes "$([ -s "$work/out20/samples.jsonl" ] && echo yes || echo no)"
check "a worker that outlives the stop: not marked fetched" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
check "a worker that outlives the stop: the log says so" yes "$(grep -q "not marked fetched" "$work/out20/bakeoff-proof.log" && echo yes || echo no)"
FAKE_BENCH_STATUS="done" bash "$script" "$work/app.apk" "$work/spec.json" "$work/out20b" >/dev/null 2>&1
check "a worker that outlived the stop: the next run keeps its folder" yes "$(compgen -G "$FAKE_DIR/app/files/bench-kept-*" >/dev/null && echo yes || echo no)"
# The stop itself hangs: the worker may still be writing, so nothing is marked fetched either.
fresh
hung_hup=1 hung_run 60 "$work/out21" "${caps[@]}" BAKEOFF_STOP_WAIT_S=2 FAKE_HANG='am stopservice'
check "a stop that hangs mid-benchmark: exit 130" 130 "$hung_status"
check "a stop that hangs mid-benchmark: not marked fetched" no "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"
nothing_left "a stop that hangs mid-benchmark"
# A worker that ends at the stop: marked fetched, as before.
fresh
hung_hup=1 hung_run 60 "$work/out22" "${caps[@]}" BAKEOFF_STOP_WAIT_S=2
check "a worker that ends at the stop: marked fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"

# T-364 5. The phone drops the cleanup's first volume set: it tries once more.
fresh
hung_hup=1 hung_run 60 "$work/out23" "${caps[@]}" FAKE_VOLUME_FLAKY=1
check "a dropped volume set: exit 130" 130 "$hung_status"
check "a dropped volume set: the volume is back after a second try" 7 "$(cat "$FAKE_DIR/volume")"
check "a dropped volume set: the log says the second try worked" yes "$(grep -q "media volume put back to 7 on a second try" "$work/out23/bakeoff-proof.log" && echo yes || echo no)"

# T-364 6. The last run's results can't be moved aside: the run stops before it starts the benchmark, and writes
# nothing into the old folder.
fresh
mkdir -p "$FAKE_DIR/app/files/bench" && : >"$FAKE_DIR/app/files/bench/.started" && echo old >"$FAKE_DIR/app/files/bench/samples.jsonl"
chmod 555 "$FAKE_DIR/app/files"
bash "$script" "$work/app.apk" "$work/spec.json" "$work/out24" >"$work/out24.log" 2>&1
status=$?
chmod 755 "$FAKE_DIR/app/files"
check "a keep that can't move: exit 1" 1 "$status"
check "a keep that can't move: says so" yes "$(grep -q "could not move the last run's results aside" "$work/out24.log" && echo yes || echo no)"
check "a keep that can't move: the benchmark never started" 0 "$(grep -c 'am start-foreground-service' "$FAKE_DIR/calls")"
check "a keep that can't move: the old folder is untouched" old "$(cat "$FAKE_DIR/app/files/bench/samples.jsonl")"
left_quiet_volume() { check "$1: the media volume is back to what was found" 7 "$(cat "$FAKE_DIR/volume")"; }
left_quiet_volume "a keep that can't move"

# PR #62: done can be visible before the worker writes ended. Only a pull started after ended may mark WAVs fetched.
fresh
hung_run 60 "$work/out25" "${caps[@]}" FAKE_BENCH_STATUS=done FAKE_DELAY_ENDED=1
check "done just before ended: exit 0" 0 "$hung_status"
check "done just before ended: the worker ended before the pull" yes \
  "$(awk '/test -e files\/bench\/ended/ {n++} /exec-out run-as/ && !p {p=1; ended=(n >= 2)} END {print ended ? "yes" : "no"}' "$FAKE_DIR/calls")"
check "done just before ended: results marked fetched" yes "$([ -e "$FAKE_DIR/app/files/bench/.pulled" ] && echo yes || echo no)"

polling_cases
reconnect_cases
truncated_pull_cases
report
