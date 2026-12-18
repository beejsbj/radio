#!/usr/bin/env bash
# T-231: time spoken replies inside a real call while the phone is locked, and record where
# Android runs Radio meanwhile.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
#     app/proof/locked-speech-probe.sh APK|- PLAN OUT_DIR
#
# Run it on bjslab under the phone lock, as one script. APK is a debug build signed with bjslab's
# debug key (or - to keep what is installed). Installing replaces the build on the phone, so it needs
# INSTALL_OK=yes, given once that is agreed. PLAN is a file of steps, one a line, run in order inside
# one call:
#
#   run TAG [probe extras...]   speak the probe's replies (CallProbeService), e.g.
#                               run baseline --ei replies 10
#                               run prio --ei replies 10 --es priority urgent_audio
#   adb ARGS...                 an adb shell command between runs, logged with its output (a phone
#                               setting a candidate needs; the plan must undo it in a later step)
#   finally adb ARGS...         an adb shell command run after the plan whatever happened, to undo
#                               a setting (it runs even when a run is cut short; put these lines
#                               first in the plan, so they are read before anything can stop it)
#   restart-call                end the call and start a new one (after a setting that only
#                               applies when a call starts, such as its foreground-service types)
# CALL_ENGINE=kokoro|supertonic in the environment starts the call with that speech engine (T-237;
# unset: the app's default).
#
#   grant-mic                   grant RECORD_AUDIO if it isn't already, so a call started after it
#                               (restart-call) gets its real microphone foreground-service type. A
#                               grant made here is revoked at the end; one found is left alone.
#
# The call is CallService's real one (START_CALL from a shell: foreground service, media playback),
# following Otto's stream. Nothing is sent to a bot and the microphone is never opened: the probe
# speaks fixed replies through the call's audio front, at media volume 0.
#
# It never wakes or unlocks the phone and stops, changing nothing, when the phone is not locked or a
# Radio call is already running (it would hang that call up).
# Media volume is read, set to 0 and checked before the call and at every poll; if it is ever not 0
# the call is ended at once. The volume found is put back at the end. The microphone's record
# (RECORD_AUDIO app-op access times, Radio's own active recordings) is logged before and after, so whether
# anything recorded is on record rather than asserted. Other apps' recordings are never read (T-347).
set -uo pipefail

apk=${1:?usage: locked-speech-probe.sh APK|- PLAN OUT_DIR}
plan=${2:?plan file}
out=${3:?output dir}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
service=$package/.calling.CallService
probe=$package/.calling.CallProbeService
adb=(adb -s "$serial")
# shellcheck source=app/proof/phone-checks.sh
source "$(dirname "$0")/phone-checks.sh"
settings_log=${PHONE_SETTINGS_LOG:-/home/admin/.cache/cockpit-radio/phone-settings.log}
mkdir -p "$out"

step() { printf '\n== %s  %s\n' "$(date -u +%FT%TZ)" "$*"; }
locked() { "${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'" | tr -d '\r' | head -1; }
volume() { "${adb[@]}" shell cmd media_session volume --stream 3 --get 2>&1 | grep -o 'volume is [0-9]*'; }
pid() { "${adb[@]}" shell pidof "$package" | tr -d '\r'; }
end_call() {
  "${adb[@]}" shell am start-foreground-service -n "$service" -a dev.burooj.cockpitradio.action.END_CALL >/dev/null
}
placement() {
  local p
  p=$(pid)
  [[ -n $p ]] || { echo "(no process)"; return; }
  echo "pid $p: $("${adb[@]}" shell "grep Cpus_allowed_list /proc/$p/status; cat /proc/$p/cgroup" | tr '\n' ' ')"
  "${adb[@]}" shell dumpsys activity processes "$package" \
    | grep -E 'ProcessRecord|curProcState|curSchedGroup|setSchedGroup|adjType|setProcState|curAdj|setAdj' | head -12
}
threads() {
  local p
  p=$(pid)
  [[ -n $p ]] && "${adb[@]}" shell top -H -b -n 1 -p "$p" -o TID,PR,NI,PCY,CPU,%CPU,S,CMD 2>/dev/null | head -14
}

# Radio's own recording sessions only (T-347). Other apps' sessions must never be read: the filter runs on the phone,
# so a line that names neither Radio's package nor its uid never leaves it. Without the uid, nothing is looked at.
# "none" means the record was read and holds none of Radio's: a dump that failed, or one without the recording record
# (a changed format), says so instead (PR #50 round 1), and only a marker word leaves the phone. A read adb lost
# (nothing came back, not even the READ_OK the phone's shell prints first) says so too (round 4).
mic_record() {
  "${adb[@]}" shell cmd appops get "$package" RECORD_AUDIO
  local uid sessions
  uid=$("${adb[@]}" shell cmd package list packages -U "$package" | tr -d '\r' | grep -Eo "^package:$package uid:[0-9]+" | grep -Eo '[0-9]+$')
  if [[ -z $uid ]]; then
    echo "Radio's uid could not be read: its recording sessions were not looked at"
    return
  fi
  sessions=$("${adb[@]}" shell "d=\$(dumpsys audio) || { echo AUDIO_DUMP_FAILED; exit 0; }; case \"\$d\" in *RecordActivityMonitor*) ;; *) echo NO_RECORDING_RECORD; exit 0 ;; esac; echo READ_OK; printf '%s\n' \"\$d\" | grep -E 'pack(age)?:$package([^.A-Za-z0-9_]|\$)|uid:$uid([^0-9]|\$)'" | tr -d '\r' | head -17)
  case $sessions in
    READ_OK) sessions="" ;;
    READ_OK$'\n'*) sessions=${sessions#READ_OK$'\n'} ;;
    AUDIO_DUMP_FAILED|NO_RECORDING_RECORD) ;;
    *) sessions=LOST ;;
  esac
  case $sessions in
    LOST) echo "the audio read failed over adb: Radio's recording sessions were not read" ;;
    AUDIO_DUMP_FAILED) echo "the audio dump failed: Radio's recording sessions were not read" ;;
    NO_RECORDING_RECORD) echo "the audio dump has no recording record (has its format changed?): Radio's recording sessions were not read" ;;
    *) echo "Radio's recording sessions (uid $uid): ${sessions:-none}" ;;
  esac
}

{
found_volume="" mic_granted_here=0 call_started=0 call_ended=0
restore() {
  # Ctrl-C, or a closing SSH session, reaches the whole pipeline: tee dies first, and the next line this
  # cleanup prints would kill it with SIGPIPE before it ended the call (PR #36 round 3). So it runs in a
  # subshell that ignores SIGPIPE: set there, because the shell exiting on a signal doesn't keep (bash 3.2)
  # or doesn't apply (it is a trap's own context) a disposition set before.
  (
  trap '' PIPE
  # The call first (T-237, Sonnet's review of PR #8): a reply the probe is still speaking must not be
  # spoken at the volume the phone was found at. The normal path has ended it already. Only a call this
  # run started: an exit before that (phone not locked, no INSTALL_OK, ...) changes nothing, and must not
  # hang up a call Burooj is in (PR #36 round 2).
  if (( call_started && ! call_ended )); then
    step "end the call, before anything is put back"
    end_call
    sleep 1
  fi
  if (( mic_granted_here )); then
    step "RECORD_AUDIO back to not granted, as found"
    "${adb[@]}" shell pm revoke "$package" android.permission.RECORD_AUDIO
    echo "$(date -u +%FT%TZ) T-231 pm revoke $package RECORD_AUDIO (undoes this run's grant)" >> "$settings_log"
  fi
  if [[ -n $found_volume ]]; then
    step "media volume back to $found_volume, as found"
    "${adb[@]}" shell cmd media_session volume --stream 3 --set "$found_volume" >/dev/null 2>&1
    volume
    echo "$(date -u +%FT%TZ) T-231 media volume back to $found_volume" >> "$settings_log"
  fi
  )
}
trap restore EXIT

step "phone state"
"${adb[@]}" get-state || exit 1
lock_state=$(locked)
echo "$lock_state"
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
[[ $lock_state == "isKeyguardShowing=true" ]] || { echo "phone is not locked: stopping without touching it"; exit 3; }
check_battery_saver || exit 7
# A call of Burooj's own is running: START_CALL would do nothing, and the end of this run would hang up
# his call; installing would end it too. Stop before anything is touched. CallService's record is in the
# dump for as long as a call is, and goes when it ends; the probe's own service is another name.
# This fails closed (PR #36 rounds 4 and 5): the whole dump is read first, and unless the command succeeded
# and the output is the dump (it has its own header) the probe can't tell, so it stops. Matching inside a
# pipe let a failed or cut-off dump read as "no call", and under pipefail a match that closed the pipe
# early did too.
# The match is the service's name, not the record's closing brace: since Android 15 the record line reads
# `ServiceRecord{<hash> u0 <pkg>/.calling.CallService c:<caller>}` (a caller after the name), and older
# ones end the name with the brace; a longer name (CallServiceX) doesn't count.
# The header is printed whether or not a service matches (AOSP ActiveServices.ServiceDumper.dumpLocked prints
# it first, then "(nothing)" when nothing does), so an idle phone passes.
# shortcut: those formats are read from AOSP source, not seen on the phone (Android 17). If the header or
# the name ever differs, a call goes unseen only by the name, and the probe stops by the header. Owed device
# proof: run the probe with a call running and with none; see "already running", then the normal start.
check_no_call_running() {
  local dump dump_status
  dump=$("${adb[@]}" shell dumpsys activity services "$package"); dump_status=$?
  if (( dump_status != 0 )) || [[ $dump != *"ACTIVITY MANAGER SERVICES"* ]]; then
    echo "could not tell whether a call is running (dumpsys exit $dump_status): stopping without touching anything"; exit 5
  fi
  if [[ $dump =~ cockpitradio/\.calling\.CallService([^A-Za-z0-9_]|$) ]]; then
    echo "a Radio call is already running: stopping without touching it"; exit 4
  fi
}
check_no_call_running
if [[ $apk != - && ${INSTALL_OK:-} != yes ]]; then
  echo "installing replaces the build on the phone: set INSTALL_OK=yes once that is agreed; stopping"; exit 1
fi
"${adb[@]}" shell "dumpsys battery | grep -E '^  (level|temperature|status|AC powered|USB powered):'" | tr -d '\r'
"${adb[@]}" shell "dumpsys thermalservice | grep -E 'Thermal Status|mThermalStatus'" | tr -d '\r' | head -2
"${adb[@]}" shell cat /proc/meminfo | grep -E 'MemTotal|MemFree|MemAvailable|SwapTotal|SwapFree'

step "media volume to 0"
found_volume=$(volume | grep -o '[0-9]*$')
echo "found: ${found_volume:-unknown}"
echo "$(date -u +%FT%TZ) T-231 media volume ${found_volume:-?} -> 0 (put back at the end)" >> "$settings_log"
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0 >/dev/null 2>&1
[[ $(volume) == "volume is 0" ]] || { echo "media volume is not 0; stopping"; exit 1; }
volume

if [[ $apk != - ]]; then
  step "install $apk"
  sha256sum "$apk"
  "${adb[@]}" install -r "$apk" || exit 1
fi
"${adb[@]}" shell dumpsys package "$package" | grep -E 'versionName|lastUpdateTime' | head -2

step "the microphone's record (before)"
"${adb[@]}" shell dumpsys package "$package" | grep 'android.permission.RECORD_AUDIO' | head -2
mic_record

step "Radio's standing with Android (before)"
"${adb[@]}" shell "dumpsys deviceidle whitelist | grep -i cockpitradio" || echo "not on the deviceidle allowlist"
"${adb[@]}" shell am get-standby-bucket "$package"
"${adb[@]}" shell cmd appops get "$package" RUN_ANY_IN_BACKGROUND

start_call() {
  # The install and the settings above took a while: look once more before the first start, so a call
  # that began in between isn't hung up by the end of this run (a restart's own call is already ended).
  (( call_started )) || check_no_call_running
  step "start a call with Otto by intent (phone stays locked)"
  call_started=1
  "${adb[@]}" shell am start-foreground-service -n "$service" \
    -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto ${CALL_ENGINE:+--es engine "$CALL_ENGINE"}
  sleep 5
  locked
  "${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground|foregroundServiceType' | head -6
  "${adb[@]}" shell "dumpsys activity oom | grep -E cockpitradio" | head -3
  placement
}
"${adb[@]}" shell "run-as $package sh -c 'rm -rf files/probe'"
"${adb[@]}" logcat -c
start_call

aborted=0
undo=()
# The plan is read on fd 3: adb shell reads stdin and would swallow it.
while read -r -u 3 kind rest; do
  [[ -z $kind || $kind == \#* ]] && continue
  if [[ $kind == finally ]]; then undo+=("${rest#adb }"); continue; fi
  if [[ $(locked) != "isKeyguardShowing=true" ]]; then
    echo "$(date -u +%T) the phone is unlocked: someone has it; stopping the plan before '$kind $rest'"
    end_call; aborted=1; break
  fi
  (( aborted )) && break
  if [[ $kind == adb ]]; then
    step "adb shell $rest"
    # shellcheck disable=SC2086
    "${adb[@]}" shell $rest
    echo "$(date -u +%FT%TZ) T-231 adb shell $rest" >> "$settings_log"
    continue
  fi
  if [[ $kind == grant-mic ]]; then
    step "RECORD_AUDIO, for the call's microphone foreground-service type"
    if "${adb[@]}" shell dumpsys package "$package" | grep -q 'android.permission.RECORD_AUDIO: granted=true'; then
      echo "already granted: left as it is"
    else
      "${adb[@]}" shell pm grant "$package" android.permission.RECORD_AUDIO && mic_granted_here=1
      echo "$(date -u +%FT%TZ) T-231 pm grant $package RECORD_AUDIO (revoked at the end)" >> "$settings_log"
    fi
    continue
  fi
  if [[ $kind == restart-call ]]; then
    step "end the call, to start another"
    end_call
    # Ended, so the end of the run has no call of its own to hang up. A call found after the wait is
    # Burooj's (T-237, PR #36 round 5): look before starting over it, and leave it alone. If this run's own
    # call is slow to go, that stops the run too, which is the safe side (it changes nothing more).
    call_ended=1
    sleep 4
    check_no_call_running
    call_ended=0
    start_call
    continue
  fi
  [[ $kind == run ]] || { echo "unknown plan step: $kind $rest"; continue; }
  read -r tag extras <<<"$rest"
  step "probe run $tag ($extras)"
  # shellcheck disable=SC2086
  "${adb[@]}" shell am startservice -n "$probe" --es tag "$tag" $extras
  last="" polls=0
  while :; do
    sleep 10
    polls=$((polls + 1))
    if [[ $(volume) != "volume is 0" ]]; then
      echo "media volume is not 0: ending the call"; end_call; aborted=1; break
    fi
    status=$("${adb[@]}" shell "run-as $package cat files/probe/status.txt" 2>/dev/null | tr -d '\r')
    [[ $status != "$last" ]] && { echo "$(date -u +%T) $status"; last=$status; }
    if (( polls % 3 == 1 )); then
      placement; threads
      "${adb[@]}" shell "dumpsys activity oom | grep -E cockpitradio" | head -2
    fi
    case $status in done*|failed*|refused*) break ;; esac
    (( polls > 180 )) && { echo "run took over 30 minutes; moving on"; break; }
  done
done 3< "$plan"

for u in ${undo[@]+"${undo[@]}"}; do  # (empty-safe under set -u on bash 3.2, as the Mac tests run it)
  step "undo: adb shell $u"
  # shellcheck disable=SC2086
  "${adb[@]}" shell $u
  echo "$(date -u +%FT%TZ) T-231 adb shell $u (undo)" >> "$settings_log"
done

step "bring the results back"
"${adb[@]}" exec-out run-as "$package" tar cf - -C files/probe . | tar xf - -C "$out"
ls -l "$out"

step "end the call"
end_call
call_ended=1
sleep 3
"${adb[@]}" shell dumpsys activity services "$package" | grep -E 'ServiceRecord|isForeground' || echo "(no services: call ended)"

step "Radio's standing with Android (after)"
"${adb[@]}" shell "dumpsys deviceidle whitelist | grep -i cockpitradio" || echo "not on the deviceidle allowlist"
"${adb[@]}" shell am get-standby-bucket "$package"
"${adb[@]}" shell cmd appops get "$package" RUN_ANY_IN_BACKGROUND

step "the microphone's record (after)"
mic_record

step "Radio's log"
radio_log "$package" RadioVoiceFront RadioProbe RadioCall RadioCallService | grep -v -i 'key' | tail -80

step "phone left as it was"
volume
locked
"${adb[@]}" shell "dumpsys power | grep -E 'mWakefulness='" | tr -d '\r' | head -1
} 2>&1 | tee "$out/probe.log"
