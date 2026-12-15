#!/usr/bin/env bash
# The phone's shell, for the proof scripts' tests (T-347, PR #50 round 1). Source it from a stand-in `adb`, and pass
# `stand_in_phone` the command line adb was given (after `-s SERIAL`). It runs that line as the phone would, against a
# phone where another app (a messenger) is recording, has crashed, and is on the battery allowlist, and appends
# everything the phone gives back to $STAND_IN_EGRESS: what crossed from the phone to bjslab. A filter that runs on
# bjslab instead of the phone lets the messenger into that file, and the test that reads it goes red.
#
# STAND_IN_AUDIO picks the audio dump: unset for the usual one; `fail` (dumpsys fails), `nosection` (no recording
# record: a changed format) or `notradio` (only the messenger is recording).
#
# Radio is dev.burooj.cockpitradio, uid 10345, pid 2345. The messenger is uid 10111, pid 3456; a look-alike package
# (dev.burooj.cockpitradio.other) has uid 103456 and pid 23456.

stand_in_dumpsys() {
  case "$1 ${2:-}" in
    "audio "*)
      case ${STAND_IN_AUDIO:-} in
        fail) return 1 ;;
        nosection) echo "  Audio routes: speaker"; return 0 ;;
        notradio) echo "  RecordActivityMonitor dump time: 12:00:00"
                  echo "  rec: session:41 -- source:VOICE_COMMUNICATION -- uid:10111 -- pack:com.example.messenger -- silenced:false"
                  return 0 ;;
      esac
      echo "  RecordActivityMonitor dump time: 12:00:00"
      echo "  rec: session:41 -- source:VOICE_COMMUNICATION -- uid:10111 -- pack:com.example.messenger -- silenced:false"
      echo "  rec: session:57 -- source:VOICE_RECOGNITION -- uid:10345 -- pack:dev.burooj.cockpitradio -- silenced:false"
      echo "  rec: session:58 -- source:MIC -- uid:103456 -- pack:dev.burooj.cockpitradio.other -- silenced:false" ;;
    "deviceidle whitelist")
      echo "system-excidle,com.example.messenger,10111"
      echo "user,dev.burooj.cockpitradio,10345" ;;
    "activity oom")
      echo "    Proc # 0: fg     T/A/TOP  LCMN  t: 0 3456:com.example.messenger/u0a111 (top-activity)"
      echo "    Proc #12: fg     T/S/FGS  LCMN  t: 0 2345:dev.burooj.cockpitradio/u0a345 (fg-service)" ;;
  esac
}

# `logcat -d [-v time] -s TAG...`: the log's lines under those tags, in -v time's format.
stand_in_logcat() {
  local tags=() a s=0 line tag t
  for a in "$@"; do
    case $a in
      -s) s=1 ;;
      -*) ;;
      *) [ "$s" = 1 ] && tags+=("${a%%:*}") ;;
    esac
  done
  while IFS= read -r line; do
    tag=${line#* * ?/}; tag=${tag%%(*}
    for t in "${tags[@]}"; do [ "$t" = "$tag" ] && { echo "$line"; break; }; done
  done <<'LOG'
12-15 10:00:00.000 I/RadioCall( 2345): call started
12-15 10:00:00.100 I/RadioBench( 2345): round 1 of 5
12-15 10:00:00.200 I/RadioTurnTiming( 2345): turn-end atMs=4550 chars=17
12-15 10:00:01.000 E/AndroidRuntime( 2345): FATAL EXCEPTION: main
12-15 10:00:01.000 E/AndroidRuntime( 2345): Process: dev.burooj.cockpitradio, PID: 2345
12-15 10:00:01.000 E/AndroidRuntime( 2345): java.lang.IllegalStateException: radio's own crash
12-15 10:00:02.000 E/AndroidRuntime( 3456): FATAL EXCEPTION: main
12-15 10:00:02.000 E/AndroidRuntime( 3456): Process: com.example.messenger, PID: 3456
12-15 10:00:02.000 E/AndroidRuntime( 3456): java.lang.RuntimeException: messenger crash
12-15 10:00:03.000 E/AndroidRuntime(23456): FATAL EXCEPTION: main
12-15 10:00:03.000 E/AndroidRuntime(23456): Process: dev.burooj.cockpitradio.other, PID: 23456
12-15 10:00:03.000 E/AndroidRuntime(23456): java.lang.RuntimeException: look-alike crash
12-15 10:00:04.000 I/Messenger( 3456): message from someone
LOG
}

# Runs [adb's arguments] as the phone: `shell "a | b"` runs the whole line on the phone; `shell cmd args` and
# `logcat args` give back the command's whole output, as adb does, for bjslab to filter.
stand_in_phone() {
  local line
  if [ "$1" = shell ]; then shift; fi
  line="$*"
  # shellcheck disable=SC2329  # called by the line eval runs
  dumpsys() { stand_in_dumpsys "$@"; }
  # shellcheck disable=SC2329
  logcat() { stand_in_logcat "$@"; }
  eval "$line" | tee -a "${STAND_IN_EGRESS:-/dev/null}"
  return "${PIPESTATUS[0]}"
}
