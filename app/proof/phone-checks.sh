#!/usr/bin/env bash
# Checks of the phone's state that a speed proof needs before its numbers mean anything (T-347). Source it; it
# needs `adb` (an array: the adb command with its serial) set. Each prints what it saw, for the run's log.

# Battery Saver: with it on, Samsung puts Radio in its `cpuset:/abnormal` group, and speech that renders in a few
# seconds took 30 to 168 s (the 2026-12-15 phone session). Succeed only when it is off. When it is on, or can't be
# read, fail, unless BATTERY_SAVER_OK=yes: then the run goes on and its log says the timings aren't comparable.
# `settings get` prints `null` for a setting never set, which is off.
# shellcheck disable=SC2154  # adb is the caller's
check_battery_saver() {
  local value
  value=$("${adb[@]}" shell settings get global low_power 2>/dev/null | tr -d '\r[:space:]')
  echo "Battery Saver (settings global low_power): ${value:-unreadable}"
  case $value in
    0|null) return 0 ;;
    1) local why="Battery Saver is on: Android throttles Radio, so the timings would not be comparable" ;;
    *) local why="could not read whether Battery Saver is on" ;;
  esac
  if [ "${BATTERY_SAVER_OK:-}" = yes ]; then
    echo "$why; BATTERY_SAVER_OK=yes, so going on: mark these timings as not comparable"
    return 0
  fi
  echo "$why. Turn it off, or set BATTERY_SAVER_OK=yes to run anyway; stopping without touching anything"
  return 1
}

# Charging, with the battery over MIN_BATTERY percent (default 50): a run that needs the phone on its charger checks
# it rather than trusting its README (T-347). Succeed only when a power source is on and the level is over the line;
# a battery that can't be read fails, and so does a MIN_BATTERY that isn't a whole number (PR #50 round 1).
# shellcheck disable=SC2154  # adb is the caller's
check_charging() {
  local dump level powered min=${MIN_BATTERY:-50}
  case $min in ''|*[!0-9]*) echo "MIN_BATTERY must be a whole number, not '$min'; stopping without touching anything"; return 1 ;; esac
  # Only the level and the power sources leave the phone.
  dump=$("${adb[@]}" shell "dumpsys battery | grep -E '^ *(level|AC powered|USB powered|Wireless powered|Dock powered):'" 2>/dev/null | tr -d '\r')
  level=$(printf '%s\n' "$dump" | sed -n 's/^ *level: *\([0-9][0-9]*\) *$/\1/p' | head -1)
  powered=$(printf '%s\n' "$dump" | grep -Ec '^ *(AC|USB|Wireless|Dock) powered: true *$')
  echo "battery: level ${level:-unreadable}, power sources on: $powered"
  if [ -z "$level" ]; then echo "could not read the battery; stopping without touching anything"; return 1; fi
  if [ "$powered" -eq 0 ]; then echo "the phone is not charging; stopping without touching anything"; return 1; fi
  if [ "$level" -le "$min" ]; then echo "the battery is at $level%, not over $min%; stopping without touching anything"; return 1; fi
  return 0
}

# Radio's log (T-347, PR #50): the lines under Radio's own [tags], and AndroidRuntime's crash lines only from a process
# that was Radio's. Read and filtered on the phone, so another app's crash trace never leaves it: AndroidRuntime is every
# app's tag, and `logcat -s ... AndroidRuntime` would bring every app's crashes to bjslab. A crash block is a "FATAL
# EXCEPTION" line, then "Process: <package>, PID: <pid>", then its trace, every line carrying the dead process's pid.
# A pid counts as Radio's only from a Process line (its own pid, Radio's package, the whole message) that directly
# follows that pid's "FATAL EXCEPTION" line, and stops counting when any other line follows one: a pid Android reused
# for another app. Another app's crash whose message, or a later line of whose trace, reads like Radio's Process line
# stays on the phone. The "FATAL EXCEPTION" line is held until the line after it says whose it is.
# shellcheck disable=SC2154  # adb is the caller's
radio_log() { # package, then Radio's tags
  local pkg=$1; shift
  # shellcheck disable=SC2016  # expanded by the phone's shell
  local filter='{ k=" "; h=""; hp=""; while IFS= read -r l; do
  case "$l" in *"/AndroidRuntime("*) ;; *) echo "$l"; continue ;; esac
  n=${l#*"/AndroidRuntime("}; n=${n%%")"*}; n=${n##*" "}; m=${l#*"): "}
  case "$m" in "FATAL EXCEPTION:"*) h=$l; hp=$n; continue ;; esac
  if [ "$hp" = "$n" ]; then
    hp=""
    case "$m" in
      "Process: PKG, PID: $n") case "$k" in *" $n "*) ;; *) k="$k$n " ;; esac; echo "$h"; h=""; echo "$l"; continue ;;
      *) case "$k" in *" $n "*) k="${k%% $n *} ${k#* $n }" ;; esac; h=""; continue ;;
    esac
  fi
  case "$k" in *" $n "*) echo "$l" ;; esac
done; }'
  "${adb[@]}" shell "logcat -d -v time -s $* AndroidRuntime | ${filter//PKG/$pkg}"
}

# Runs a command (or a shell function) for at most $1 seconds (it fires within that plus 1 s: SECONDS counts whole
# seconds); then stops it and everything it started (TERM, then KILL after 1 s), and returns 124. An adb that hangs
# must not keep the phone lock held, and a child left running holds the lock's fd. macOS has no `timeout`. The caller
# must not ignore TERM: children inherit an ignored signal. The command ignores INT, on every bash (bash 3.2 does that
# for a background job, bash 5 doesn't): a Ctrl-C goes to the caller, whose stop ends the whole tree, rather than
# killing the command and leaving its children to pid 1, out of reach. With BOUNDED_DIR set, the command's pid is a
# file there while it runs, for a caller's stop to end it.
process_tree() { local p; for p in $(pgrep -P "$1"); do process_tree "$p"; done; echo "$1"; }
bounded() { # seconds, then the command
  local deadline=$((SECONDS + $1 + 1)) pid tree grace=10 status
  shift
  (trap '' INT; "$@") &
  pid=$!
  [ -n "${BOUNDED_DIR:-}" ] && : >"$BOUNDED_DIR/$pid"
  while kill -0 "$pid" 2>/dev/null; do
    if ((SECONDS >= deadline)); then
      tree=$(process_tree "$pid") # before the TERM: a child whose parent dies moves to pid 1
      # shellcheck disable=SC2086  # one word per pid
      kill -TERM $tree 2>/dev/null
      # shellcheck disable=SC2086
      while kill -0 $tree 2>/dev/null && ((grace-- > 0)); do sleep 0.1; done
      # shellcheck disable=SC2086
      kill -KILL $tree 2>/dev/null
      { wait "$pid"; } 2>/dev/null
      [ -n "${BOUNDED_DIR:-}" ] && rm -f "$BOUNDED_DIR/$pid"
      return 124
    fi
    sleep 0.1
  done
  wait "$pid"
  status=$?
  [ -n "${BOUNDED_DIR:-}" ] && rm -f "$BOUNDED_DIR/$pid"
  return "$status"
}
