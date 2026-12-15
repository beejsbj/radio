#!/usr/bin/env bash
# The phone's shell, for the proof scripts' tests (T-347, PR #50). Source it from a stand-in `adb`, and pass
# `stand_in_phone` the command line adb was given (after `-s SERIAL`). It runs that line as the phone would, against a
# phone where another app (a messenger) records, has crashed, is on the battery allowlist, holds a window and a wake
# lock, and asks for the network; and it appends everything the phone gives back to $STAND_IN_EGRESS: what crossed
# from the phone to bjslab. `stand_in_foreign FILE` prints each line of FILE that is neither Radio's own nor the
# phone's own state (an allowlist, PR #50 round 2): a filter that runs on bjslab instead of the phone puts lines
# there, and the test that reads it goes red, whatever words they hold.
#
# Radio is dev.burooj.cockpitradio, uid 10345. It crashed as pid 2345, and again as pid 5678, which the messenger
# then reused and crashed in. The messenger is uid 10111, pid 3456. A look-alike package (dev.burooj.cockpitradio.other)
# has uid 103456 and pid 23456. Another app (pid 4567) crashed with Radio's "Process: ..., PID: 4567" in its message,
# and a notes app (pid 6789) with a later line of its trace that is exactly Radio's "Process: ..., PID: 6789".
#
# What the phone says, by environment: STAND_IN_AUDIO (unset; `fail`: dumpsys fails; `nosection`: no recording
# record, a changed format; `notradio`: only the messenger records), STAND_IN_KEYGUARD (true), STAND_IN_WAKE (Asleep),
# STAND_IN_WIFI (1: on Wi-Fi; 0: not), STAND_IN_LEVEL (80), STAND_IN_AC (true).

# Radio's own lines, as each dump prints them: the only lines of a dump that may cross to bjslab.
STAND_IN_RADIO_LINES=$(cat <<'RADIO'
  rec: session:57 -- source:VOICE_RECOGNITION -- uid:10345 -- pack:dev.burooj.cockpitradio -- silenced:false
user,dev.burooj.cockpitradio,10345
    Proc #12: fg     T/S/FGS  LCMN  t: 0 2345:dev.burooj.cockpitradio/u0a345 (fg-service)
12-15 10:00:00.000 I/RadioCall( 2345): call started
12-15 10:00:00.100 I/RadioBench( 2345): round 1 of 5
12-15 10:00:00.200 I/RadioTurnTiming( 2345): turn-end atMs=4550 chars=17
12-15 10:00:01.000 E/AndroidRuntime( 2345): FATAL EXCEPTION: main
12-15 10:00:01.000 E/AndroidRuntime( 2345): Process: dev.burooj.cockpitradio, PID: 2345
12-15 10:00:01.000 E/AndroidRuntime( 2345): java.lang.IllegalStateException: radio's own crash
12-15 10:00:05.000 E/AndroidRuntime( 5678): FATAL EXCEPTION: main
12-15 10:00:05.000 E/AndroidRuntime( 5678): Process: dev.burooj.cockpitradio, PID: 5678
12-15 10:00:05.000 E/AndroidRuntime( 5678): java.lang.IllegalStateException: radio's second crash
RADIO
)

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
    "window "*)
      echo "  Window #4 Window{4b1 u0 com.example.messenger/com.example.messenger.ChatActivity}:"
      echo "    mOwnerUid=10111 showForAllUsers=false package=com.example.messenger"
      echo "    isKeyguardShowing=${STAND_IN_KEYGUARD:-true}" ;;
    "power "*)
      echo "  PARTIAL_WAKE_LOCK 'messenger:sync' ACQ=-2s (uid=10111 pid=3456 ws=null)"
      echo "  mWakefulness=${STAND_IN_WAKE:-Asleep}" ;;
    "connectivity "*)
      echo "  Requests: uid/pid:10111/3456 request=NetworkRequest [ REQUEST id=12 ] com.example.messenger"
      [ "${STAND_IN_WIFI:-1}" = 1 ] && echo "  NetworkAgentInfo{network{100} ni{WIFI CONNECTED extra: home} }"
      return 0 ;;
    "battery "*)
      echo "Current Battery Service state:"
      echo "  AC powered: ${STAND_IN_AC:-true}"
      echo "  USB powered: false"
      echo "  Wireless powered: false"
      echo "  status: 2"
      echo "  level: ${STAND_IN_LEVEL:-80}"
      echo "  temperature: 300" ;;
    "thermalservice "*)
      echo "  Thermal Status: 0"
      echo "  HAL ready: true" ;;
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
12-15 10:00:04.000 E/AndroidRuntime( 4567): FATAL EXCEPTION: main
12-15 10:00:04.000 E/AndroidRuntime( 4567): Process: com.example.other, PID: 4567
12-15 10:00:04.000 E/AndroidRuntime( 4567): java.lang.IllegalStateException: sibling reported: Process: dev.burooj.cockpitradio, PID: 4567
12-15 10:00:04.000 E/AndroidRuntime( 4567):     at com.example.other.Secret.read(Secret.java:12)
12-15 10:00:04.200 E/AndroidRuntime( 6789): FATAL EXCEPTION: main
12-15 10:00:04.200 E/AndroidRuntime( 6789): Process: com.example.notes, PID: 6789
12-15 10:00:04.200 E/AndroidRuntime( 6789): java.lang.IllegalStateException: notes crash
12-15 10:00:04.200 E/AndroidRuntime( 6789): Process: dev.burooj.cockpitradio, PID: 6789
12-15 10:00:04.200 E/AndroidRuntime( 6789):     at com.example.notes.Draft.read(Draft.java:7)
12-15 10:00:04.500 I/Messenger( 3456): message from someone
12-15 10:00:05.000 E/AndroidRuntime( 5678): FATAL EXCEPTION: main
12-15 10:00:05.000 E/AndroidRuntime( 5678): Process: dev.burooj.cockpitradio, PID: 5678
12-15 10:00:05.000 E/AndroidRuntime( 5678): java.lang.IllegalStateException: radio's second crash
12-15 10:00:09.000 E/AndroidRuntime( 5678): FATAL EXCEPTION: main
12-15 10:00:09.000 E/AndroidRuntime( 5678): Process: com.example.messenger, PID: 5678
12-15 10:00:09.000 E/AndroidRuntime( 5678): java.lang.RuntimeException: messenger crash in a reused pid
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

# The lines of [file] that are neither Radio's own (STAND_IN_RADIO_LINES) nor the phone's own state: a marker word the
# scripts make on the phone, a count, and the keyguard, wakefulness, battery and thermal fields they read.
stand_in_foreign() {
  local line
  while IFS= read -r line; do
    line=${line%$'\r'}
    [ -z "$line" ] && continue
    printf '%s\n' "$STAND_IN_RADIO_LINES" | grep -qxF -- "$line" && continue
    printf '%s\n' "$line" | grep -qxE \
      'AUDIO_DUMP_FAILED|NO_RECORDING_RECORD|READ_OK|[0-9]+|isKeyguardShowing=(true|false)|[[:space:]]*mWakefulness=[A-Za-z]+|[[:space:]]*(AC|USB|Wireless|Dock) powered: (true|false)|[[:space:]]*(level|temperature|status): [0-9]+|[[:space:]]*Thermal Status: [0-9]+' \
      && continue
    printf '%s\n' "$line"
  done < "$1"
}
