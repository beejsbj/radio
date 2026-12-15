#!/usr/bin/env bash
# Tests for app/proof/locked-speech-probe.sh's undo (T-237, Sonnet's review of PR #8): when the script
# is cut short, the call is ended BEFORE the media volume is put back, so a reply still being spoken
# is never spoken at the volume the phone was found at. A stand-in `adb` plays a locked phone and
# records every command; a stand-in `sleep` returns at once.
#
#   app/proof/test-locked-speech-probe.sh
#   PROBE=/path/to/another/locked-speech-probe.sh app/proof/test-locked-speech-probe.sh
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
probe="${PROBE:-$here/locked-speech-probe.sh}"
work="$(mktemp -d)" || exit 1
[ -n "$work" ] && [ -d "$work" ] || exit 1
trap 'rm -rf "$work"' EXIT
fails=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; fails=$((fails + 1)); fi; }

mkdir -p "$work/bin"
echo 7 > "$work/volume"
cat > "$work/bin/sleep" <<'SH'
#!/usr/bin/env bash
exit 0
SH
cat > "$work/bin/adb" <<SH
#!/usr/bin/env bash
# A locked phone whose media volume is $work/volume. adb -s SERIAL ...
# shellcheck source=app/proof/stand-in-phone.sh
source "$here/stand-in-phone.sh"
[ "\$1" = "-s" ] && shift 2
echo "\$*" >> "$work/log"
case "\$*" in
  get-state) echo device ;;
  *"list packages -U dev.burooj.cockpitradio"*) [ -n "\${FAKE_NO_UID:-}" ] || echo "package:dev.burooj.cockpitradio uid:10345" ;;
  # The phone's shell runs the line it is given, on a phone where another app records, crashes and is allowlisted;
  # what comes back is in \$STAND_IN_EGRESS (T-347, PR #50 round 1).
  # FAKE_AUDIO_LOST: adb loses the phone during the audio read, so nothing comes back and adb exits 1.
  *"dumpsys audio"*) [ -z "\${FAKE_AUDIO_LOST:-}" ] || exit 1; stand_in_phone "\$@" ;;
  *"dumpsys deviceidle"*|*"dumpsys activity oom"*|*"logcat -d"*) stand_in_phone "\$@" ;;
  *"settings get global low_power"*) echo "\${FAKE_LOW_POWER-0}" ;;
  *"dumpsys window"*) STAND_IN_KEYGUARD=\${FAKE_KEYGUARD:-true} stand_in_phone "\$@" ;;
  *"dumpsys power"*|*"dumpsys battery"*|*"dumpsys thermalservice"*|*"dumpsys connectivity"*) stand_in_phone "\$@" ;;
  *"media_session volume --stream 3 --get"*) echo "volume is \$(cat "$work/volume")" ;;
  *"media_session volume --stream 3 --set"*) [ -n "\${FAKE_VOLUME_STUCK:-}" ] || { args="\$*"; echo "\${args##* }" > "$work/volume"; } ;;
  "install "*) [ -z "\${FAKE_INSTALL_FAILS:-}" ] || exit 1 ;;
  # The probe service starting is where the script gets cut short, as a Ctrl-C would: TERM to the shell that runs it.
  # What the dump says is chosen by FAKE_DUMP: a dump that fails, one that is empty, one without its header,
  # or (FAKE_CALL_RUNNING) one that names the call and then goes on for a long time, so a reader that
  # stops at the first match closes the pipe on adb (T-237 PR #36 round 4).
  *"dumpsys activity services"*)
    case "\${FAKE_DUMP:-ok}" in
      fail) echo "Can't find service: activity" >&2; exit 1 ;;
      empty) ;;
      noheader) echo "something that is not the dump" ;;
      headerthenfail) echo "ACTIVITY MANAGER SERVICES (dumpsys activity services)"; echo "  User 0 active services:"; exit 1 ;;
      *)
        # FAKE_CALL_LATE: the first look finds nothing; every later one finds a call that began meanwhile.
        echo x >> "$work/dumps"
        # FAKE_CALL_AFTER_END: once this run has ended its own call, one of Burooj's is found (a restart's gap).
        [ -z "\${FAKE_CALL_AFTER_END:-}" ] || ! grep -q 'action.END_CALL' "$work/log" || FAKE_CALL_RUNNING=15
        [ -z "\${FAKE_CALL_LATE:-}" ] || [ "\$(wc -l < "$work/dumps")" -lt 2 ] || FAKE_CALL_RUNNING=15
        echo "ACTIVITY MANAGER SERVICES (dumpsys activity services)"
        if [ -n "\${FAKE_CALL_RUNNING:-}" ]; then
          echo "  User 0 active services:"
          case "\${FAKE_CALL_RUNNING}" in
            # Android 15 and later: a caller after the name, and no intent line
            15) echo "  * ServiceRecord{abc u0 dev.burooj.cockpitradio/.calling.CallService c:dev.burooj.cockpitradio}" ;;
            # Android 14 and earlier: the name ends the record, and the intent line names it too
            14) echo "  * ServiceRecord{abc u0 dev.burooj.cockpitradio/.calling.CallService}"
                echo "    intent={act=dev.burooj.cockpitradio.action.START_CALL cmp=dev.burooj.cockpitradio/.calling.CallService}" ;;
            # Another service whose name only begins the same
            other) echo "  * ServiceRecord{abc u0 dev.burooj.cockpitradio/.calling.CallServiceHelper c:dev.burooj.cockpitradio}" ;;
            *) echo "  * ServiceRecord{abc u0 dev.burooj.cockpitradio/.calling.CallService c:dev.burooj.cockpitradio}" ;;
          esac
          # The script's own last command, so a closed pipe ends it with SIGPIPE (141), as a real adb does.
          [ -z "\${FAKE_DUMP_LONG:-}" ] || exec sh -c 'i=0; while [ \$i -lt 30000 ]; do echo "    more of the dump, long enough to fill a pipe \$i"; i=\$((i + 1)); done'
        else
          echo "  (nothing)"
        fi ;;
    esac ;;
  # An interrupted run of the whole pipeline: tee dies first (the closed pipe), then the process group is told to stop.
  *"am startservice"*"CallProbeService"*)
    if [ -n "\${FAKE_CUT_GROUP:-}" ]; then
      pgid=\$(ps -o pgid= -p \$\$ | tr -d ' ')
      for pid in \$(ps -A -o pid=,pgid=,comm= | awk -v g="\$pgid" '\$2 == g && \$3 ~ /tee\$/ {print \$1}'); do kill -KILL "\$pid"; done
      kill -TERM -- "-\$pgid"
    else
      kill -TERM \$PPID
    fi
    sleep 1 ;;
esac
exit 0
SH
chmod +x "$work/bin/adb" "$work/bin/sleep"
export PATH="$work/bin:$PATH"
# Everything the stand-in phone gave back to bjslab (stand-in-phone.sh).
export STAND_IN_EGRESS="$work/egress"
# shellcheck source=app/proof/stand-in-phone.sh
source "$here/stand-in-phone.sh"
export PHONE_SETTINGS_LOG="$work/settings.log"
echo "run cut-short --ei replies 1" > "$work/plan"
echo apk > "$work/fake.apk"

bash "$probe" - "$work/plan" "$work/out" > "$work/stdout" 2>&1

end_line=$(grep -n 'action.END_CALL' "$work/log" | head -1 | cut -d: -f1)
restore_line=$(grep -n 'media_session volume --stream 3 --set 7' "$work/log" | head -1 | cut -d: -f1)
check "the script was cut short mid-run" "yes" "$(grep -q 'CallProbeService' "$work/log" && echo yes || echo no)"
check "the volume was put back to what was found" "7" "$(cat "$work/volume")"
check "the call was ended" "yes" "$([ -n "$end_line" ] && echo yes || echo no)"
check "mic record: Radio's own session is logged" "yes" "$(grep -q 'session:57' "$work/stdout" && echo yes || echo no)"
check "mic record: another app's session is never read" "0" "$(grep -c 'messenger\|10111' "$work/stdout")"
check "mic record: a uid or package that only begins like Radio's is not Radio's" "0" "$(grep -c 'session:58' "$work/stdout")"
check "the call was ended before the volume was put back" "yes" "$([ -n "$end_line" ] && [ -n "$restore_line" ] && [ "$end_line" -lt "$restore_line" ] && echo yes || echo no)"

# T-347 item 7 and PR #50 round 1 (Opus 1, 2): a whole run, on a phone where a messenger records, has crashed and is
# allowlisted. Each read about another app is filtered on the phone: nothing of the messenger's, or of a look-alike
# package's, reaches bjslab, and Radio's own lines do (the control: a filter that passed nothing would pass too).
echo "restart-call" > "$work/whole-plan"
: > "$work/log"; : > "$work/egress"; echo 7 > "$work/volume"
bash "$probe" - "$work/whole-plan" "$work/out" > "$work/stdout" 2>&1
check "a whole run: it got to Radio's log" "yes" "$(grep -q "Radio's log" "$work/stdout" && echo yes || echo no)"
check "a whole run: every line that left the phone is Radio's or the phone's own state (allowlist)" "0" "$(stand_in_foreign "$work/egress" | wc -l | tr -d ' ')"
check "a whole run: the egress was recorded (control)" "yes" "$([ -s "$work/egress" ] && echo yes || echo no)"
check "a whole run: Radio's own recording session came back" "yes" "$(grep -q 'session:57' "$work/stdout" && echo yes || echo no)"
check "a whole run: Radio's own allowlist entry came back" "yes" "$(grep -q 'user,dev.burooj.cockpitradio,10345' "$work/stdout" && echo yes || echo no)"
check "a whole run: Radio's own process came back" "yes" "$(grep -q '2345:dev.burooj.cockpitradio/' "$work/stdout" && echo yes || echo no)"
check "a whole run: Radio's own crash came back" "yes" "$(grep -q "radio's own crash" "$work/stdout" && echo yes || echo no)"

# PR #50 round 1 (Sonnet 2): "none" is a record read with nothing of Radio's in it. A dump that fails, or that has no
# recording record (a changed format), says so, rather than reading as "Radio wasn't recording".
# Round 4 (Codex): adb losing the phone during the read gives no output at all, which must not read as "none".
for audio in notradio nosection fail lost; do
  : > "$work/egress"; echo 7 > "$work/volume"
  if [ "$audio" = lost ]; then FAKE_AUDIO_LOST=1 bash "$probe" - "$work/plan" "$work/out" > "$work/stdout" 2>&1
  else STAND_IN_AUDIO=$audio bash "$probe" - "$work/plan" "$work/out" > "$work/stdout" 2>&1; fi
  case $audio in
    notradio) want="Radio's recording sessions (uid 10345): none" ;;
    nosection) want="the audio dump has no recording record (has its format changed?): Radio's recording sessions were not read" ;;
    fail) want="the audio dump failed: Radio's recording sessions were not read" ;;
    lost) want="the audio read failed over adb: Radio's recording sessions were not read" ;;
  esac
  check "mic record, $audio: says what it found" "yes" "$(grep -qxF "$want" "$work/stdout" && echo yes || echo no)"
  check "mic record, $audio: every line that left the phone is allowed" "0" "$(stand_in_foreign "$work/egress" | wc -l | tr -d ' ')"
done

# T-237 PR #36 round 2 (Opus, Haiku): on every exit before a call has started, nothing is hung up. A queued
# run that stops on an unlocked phone must not end Burooj's own live call. Each case starts a fresh log.
early() { # name, then env assignments for the run
  local name="$1"; shift
  : > "$work/log"; echo 7 > "$work/volume"
  env "$@" bash "$probe" "${probe_args[@]}" > "$work/stdout" 2>&1
  check "$name: no call was hung up" "0" "$(grep -c 'action.END_CALL' "$work/log")"
  check "$name: no call was started" "0" "$(grep -c 'action.START_CALL' "$work/log")"
}
probe_args=(- "$work/plan" "$work/out")
early "an unlocked phone" FAKE_KEYGUARD=false
check "an unlocked phone: the volume was not touched" "0" "$(grep -c 'media_session volume --stream 3 --set' "$work/log")"
# T-347: Battery Saver on, or unreadable, makes the timings meaningless: the probe stops before touching anything.
early "Battery Saver on" FAKE_LOW_POWER=1
check "Battery Saver on: the volume was not touched" "0" "$(grep -c 'media_session volume --stream 3 --set' "$work/log")"
check "Battery Saver on: says why" "yes" "$(grep -q 'Battery Saver is on' "$work/stdout" && echo yes || echo no)"
early "Battery Saver unreadable" FAKE_LOW_POWER=
probe_args=("$work/fake.apk" "$work/plan" "$work/out")
early "an install not agreed to" FAKE_KEYGUARD=true
probe_args=(- "$work/plan" "$work/out")
early "a volume that will not go to 0" FAKE_VOLUME_STUCK=1
probe_args=("$work/fake.apk" "$work/plan" "$work/out")
early "an install that fails" INSTALL_OK=yes FAKE_INSTALL_FAILS=1
check "an install that fails: the volume was put back" "7" "$(cat "$work/volume")"

probe_args=(- "$work/plan" "$work/out")
early "a call that is already running" FAKE_CALL_RUNNING=1

# T-237 PR #36 round 4 (Opus, Haiku): the check for a running call fails closed. If the dump can't be read,
# is empty, or isn't the dump, the probe can't tell, and stops with nothing started, nothing hung up and
# the volume untouched. A call named early in a long dump is found, though the reader would stop there.
no_volume_touched() { check "$1: the volume was not touched" "0" "$(grep -c 'media_session volume --stream 3 --set' "$work/log")"; }
early "a call named before a long dump" FAKE_CALL_RUNNING=1 FAKE_DUMP_LONG=1
no_volume_touched "a call named before a long dump"
running_line='a Radio call is already running: stopping without touching it'
check "a call named before a long dump: it says a call is running" "yes" "$(grep -qxF "$running_line" "$work/stdout" && echo yes || echo no)"
# T-237 PR #36 round 5 (Opus): the record's format changed with Android 15 (a caller after the name, no brace
# after it), and the phone runs 17. The name is what is matched, in either format and with or without the
# intent line, and not a longer name that begins the same.
for format in 15 14; do
  early "a call in the Android $format record format" FAKE_CALL_RUNNING=$format
  no_volume_touched "a call in the Android $format record format"
  check "a call in the Android $format record format: it says a call is running" "yes" "$(grep -qxF "$running_line" "$work/stdout" && echo yes || echo no)"
done
: > "$work/log"; echo 7 > "$work/volume"
FAKE_CALL_RUNNING=other bash "$probe" "${probe_args[@]}" > "$work/stdout" 2>&1
check "another service with a longer name is not a call" "no" "$(grep -qxF "$running_line" "$work/stdout" && echo yes || echo no)"
check "another service with a longer name is not a call: the probe went on to start its own" "yes" "$(grep -q 'action.START_CALL' "$work/log" && echo yes || echo no)"

# (Opus 3, Haiku 5) a call that begins after the first look, while the volume is being set: looked for again
# right before the probe starts its own, which would otherwise be hung up with it at the end.
: > "$work/log"; echo 7 > "$work/volume"; : > "$work/dumps"
FAKE_CALL_LATE=1 bash "$probe" "${probe_args[@]}" > "$work/stdout" 2>&1
check "a call that began after the first look: no call was started" "0" "$(grep -c 'action.START_CALL' "$work/log")"
check "a call that began after the first look: no call was hung up" "0" "$(grep -c 'action.END_CALL' "$work/log")"
check "a call that began after the first look: the volume was put back" "7" "$(cat "$work/volume")"
check "a call that began after the first look: it says a call is running" "yes" "$(grep -qxF "$running_line" "$work/stdout" && echo yes || echo no)"

# T-237 PR #36 round 5 (Haiku 2): the restart-call step ends the probe's own call, waits, and starts another. A
# call of Burooj's that begins in that gap is found, left alone (the end of the run doesn't hang it up) and
# no second call is started over it.
echo "restart-call" > "$work/restart-plan"
: > "$work/log"; echo 7 > "$work/volume"; : > "$work/dumps"
FAKE_CALL_AFTER_END=1 bash "$probe" - "$work/restart-plan" "$work/out" > "$work/stdout" 2>&1
check "a call that began while restarting: only the first start" "1" "$(grep -c 'action.START_CALL' "$work/log")"
check "a call that began while restarting: only the probe's own end" "1" "$(grep -c 'action.END_CALL' "$work/log")"
check "a call that began while restarting: the volume was put back" "7" "$(cat "$work/volume")"
check "a call that began while restarting: it says a call is running" "yes" "$(grep -qxF "$running_line" "$work/stdout" && echo yes || echo no)"

for broken in fail empty noheader headerthenfail; do
  early "a dump that is $broken" FAKE_DUMP=$broken
  no_volume_touched "a dump that is $broken"
  check "a dump that is $broken: it says it could not tell" "yes" "$(grep -qxE 'could not tell whether a call is running \(dumpsys exit [0-9]+\): stopping without touching anything' "$work/stdout" && echo yes || echo no)"
done

# T-237 PR #36 round 3 (Opus 3): when Ctrl-C or a closing SSH session reaches the whole pipeline, tee
# dies first and the cleanup used to die of SIGPIPE before it ended the call, leaving it running with
# the volume at 0. The run is its own process group here, as a terminal's job is.
: > "$work/log"; echo 7 > "$work/volume"
# SIGPIPE is put back to its default: a parent that ignores it (some do) makes bash 5.2 run the old cleanup
# to the end, and the test passes on a probe that has the bug (PR #36 round 4, Opus).
python3 -c 'import os, signal, sys; signal.signal(signal.SIGPIPE, signal.SIG_DFL); os.setpgrp(); os.execvp(sys.argv[1], sys.argv[1:])' \
  env FAKE_CUT_GROUP=1 bash -c 'bash "$1" - "$2" "$3" 2>&1 | tee "$4" > /dev/null' _ "$probe" "$work/plan" "$work/out" "$work/tee.log" > /dev/null 2>&1
# The cut run is still cleaning up when its wrapper returns: give it a moment (the real sleep: ours is a stand-in).
for _ in $(seq 100); do [ "$(cat "$work/volume")" = 7 ] && break; /bin/sleep 0.1; done
check "the whole pipeline was cut: the call was ended" "yes" "$(grep -q 'action.END_CALL' "$work/log" && echo yes || echo no)"
check "the whole pipeline was cut: the volume was put back" "7" "$(cat "$work/volume")"

[ "$fails" -eq 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
