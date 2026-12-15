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
# a battery that can't be read fails.
# shellcheck disable=SC2154  # adb is the caller's
check_charging() {
  local dump level powered min=${MIN_BATTERY:-50}
  dump=$("${adb[@]}" shell dumpsys battery 2>/dev/null | tr -d '\r')
  level=$(printf '%s\n' "$dump" | sed -n 's/^ *level: *\([0-9][0-9]*\) *$/\1/p' | head -1)
  powered=$(printf '%s\n' "$dump" | grep -Ec '^ *(AC|USB|Wireless|Dock) powered: true *$')
  echo "battery: level ${level:-unreadable}, power sources on: $powered"
  if [ -z "$level" ]; then echo "could not read the battery; stopping without touching anything"; return 1; fi
  if [ "$powered" -eq 0 ]; then echo "the phone is not charging; stopping without touching anything"; return 1; fi
  if [ "$level" -le "$min" ]; then echo "the battery is at $level%, not over $min%; stopping without touching anything"; return 1; fi
  return 0
}
