#!/usr/bin/env bash
# Tests for app/proof/phone-checks.sh (T-347 item 6): a speed proof stops when Battery Saver is on, or can't be read,
# unless BATTERY_SAVER_OK=yes says to run anyway. Also runs turn-latency-proof.sh against its stand-in adb.
# (The probe's and the bake-off's own tests cover their runs: test-locked-speech-probe.sh, test-bakeoff-locked-proof.sh.)
#
#   bash app/proof/test-phone-checks.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failed=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; failed=$((failed + 1)); fi; }

# The function on its own, against an adb that prints $LOW_POWER (CRs as a real adb shell adds them).
fake_adb() { [ "${LOW_POWER+set}" = set ] && printf '%s\r\n' "$LOW_POWER"; }
adb=(fake_adb)
# shellcheck source=app/proof/phone-checks.sh
source "$here/phone-checks.sh"
saver() { out=$(LOW_POWER="$1" BATTERY_SAVER_OK="${2:-}" check_battery_saver 2>&1); status=$?; }

saver 0;    check "off (0): goes on" 0 "$status"
saver null; check "never set (null): goes on" 0 "$status"
saver 1;    check "on (1): stops" 1 "$status"
case $out in *"Battery Saver is on"*"stopping"*) check "on: says why" ok ok ;; *) check "on: says why" "Battery Saver is on ... stopping" "$out" ;; esac
saver "";   check "unreadable (nothing printed): stops" 1 "$status"
saver "Exception: no such setting"; check "unreadable (an error): stops" 1 "$status"
saver 1 yes; check "on, BATTERY_SAVER_OK=yes: goes on" 0 "$status"
case $out in *"not comparable"*) check "on, BATTERY_SAVER_OK=yes: the log marks the timings" ok ok ;; *) check "on, BATTERY_SAVER_OK=yes: the log marks the timings" "not comparable" "$out" ;; esac
saver 1 1;  check "on, BATTERY_SAVER_OK=1 (not yes): stops" 1 "$status"

# turn-latency-proof.sh against its stand-in phone (locked, screen off, Wi-Fi): Battery Saver on stops it with exit 7,
# before it touches the volume or installs anything.
mkdir -p "$work/state" "$work/utt" "$work/kws"
touch "$work/app.apk"
out=$(PATH="$here/turn-latency/fake-adb:$PATH" FAKE_STATE="$work/state" FAKE_LOW_POWER=1 ANDROID_SERIAL=fake \
  bash "$here/turn-latency/turn-latency-proof.sh" "$work/app.apk" "$work/utt" "$work/kws" 2>&1)
check "turn latency, Battery Saver on: exit 7" 7 $?
check "turn latency, Battery Saver on: volume never set" 0 "$(grep -c 'volume --stream 3 --set' "$work/state/calls")"
check "turn latency, Battery Saver on: nothing installed" 0 "$(grep -c ' install ' "$work/state/calls")"
case $out in *"Battery Saver is on"*) check "turn latency, Battery Saver on: says why" ok ok ;; *) check "turn latency, Battery Saver on: says why" "Battery Saver is on" "$out" ;; esac

# radio_log (PR #50 round 1, Opus 2): Radio's tags and Radio's own crash come back; another app's crash, and a look-alike
# package's, stay on the phone. Against the stand-in phone, which records what it gives back.
# shellcheck source=app/proof/stand-in-phone.sh
source "$here/stand-in-phone.sh"
phone_adb() { [ "$1" = -s ] && shift 2; stand_in_phone "$@"; }
# shellcheck disable=SC2034  # read by radio_log
adb=(phone_adb -s fake)
export STAND_IN_EGRESS="$work/egress"; : >"$STAND_IN_EGRESS"
out=$(radio_log dev.burooj.cockpitradio RadioCall RadioBench)
check "radio_log: Radio's own lines" 2 "$(grep -c '/Radio' <<<"$out")"
check "radio_log: Radio's own crash, whole (the FATAL line held for its Process line)" 3 "$(grep -c 'AndroidRuntime( 2345)' <<<"$out")"
check "radio_log: every line that left the phone is Radio's (allowlist)" 0 "$(stand_in_foreign "$STAND_IN_EGRESS" | wc -l | tr -d ' ')"
check "radio_log: Radio's crash in a pid another app later reused comes back" 1 "$(grep -c "radio's second crash" <<<"$out")"
check "radio_log: the reused pid's later crash stays on the phone" 0 "$(grep -c 'messenger crash in a reused pid' "$STAND_IN_EGRESS")"
check "radio_log: a crash whose text names Radio's Process line stays on the phone" 0 "$(grep -c 'sibling reported' "$STAND_IN_EGRESS")"
check "radio_log: another app's crash with a later line exactly like Radio's Process line stays on the phone" 0 \
  "$(grep -c 'com.example.notes' "$STAND_IN_EGRESS")"

# Every proof script: whatever a script reads off the phone should be filtered there. This is a tripwire for the common
# shapes, not a proof. A line (continuation lines joined) that runs dumpsys, logcat, bugreport, ps, pm list, content
# query or cmd notification through adb passes only in one of these shapes, and a new script that reads another common
# way fails here:
#   - logcat -c (clears, reads nothing);
#   - logcat with -s and Radio's tags only (Radio..., CockpitRadio...); radio_log reads crashes;
#   - dumpsys package, activity services or activity processes, for "$package" or "$pkg" alone;
#   - a quoted on-phone pipeline made only of greps with one pattern each. At least one grep must count, or
#     every alternative in its pattern must name Radio or select an allowlisted field of the service being read.
#   - the audio probe's specific on-phone case and filter, which produce only status tokens and Radio's rows.
# This is a tripwire for recognizable text, not a shell parser. Commands assembled elsewhere, scripts pushed to the
# phone, run-as and adb pull need their own review.
radio_tags='^(Radio|CockpitRadio)[A-Za-z]*(:[VDIWEFS])?$'
reads="(dumpsys|(shell|exec-out)[[:blank:]]+['\"]?(ps|pm[[:blank:]]+list|content[[:blank:]]+query|cmd[[:blank:]]+notification))([^[:alnum:]_./-]|$)"
quoted_shell="(shell|exec-out)[ ]+(sh[ ]+-c[ ]+)?(['\"])[^\"']*$"
# One grep stage: safe options, an optional pattern flag, and one quoted or plain pattern. Match to the next
# pipe or the end, so an extra pattern, input file, redirect or command cannot hide after the first argument.
grep_stage="^[ ]*\|[ ]*grep[ ]+(((-[EFciomq]+|-m[ ]*[0-9]+|--count|--ignore-case)[ ]+)*)(-e[ ]*|--regexp[= ])?('[^']*'|[[:alnum:]_./\$\{\}]+)[ ]*"
count_flag='(^| )(-[EFciomq]*c[EFciomq]*|--count)( |$)'
radio_pattern='^(\$((package|pkg|uid)|\{(package|pkg|uid)\})|(CockpitRadio|Radio)[[:alnum:]_]*|cockpitradio|dev\.burooj\.cockpitradio(/\.[[:alnum:]_.]+)?)$'

narrow_pattern() { # dump name, pattern
  local part pattern=$2
  # The grouped alternatives here all retain a field name. Keep these specific to the service that emits them.
  case "$1:$pattern" in
    'window:isKeyguardShowing=(true|false)'|'window:isKeyguardShowing'|'window:isKeyguardShowing=true'|\
    'power:mWakefulness='|'power:mWakefulness=[A-Za-z]+'|\
    'battery:^ *(level|AC powered|USB powered|Wireless powered|Dock powered):'|\
    'battery:^  (level|temperature|status|AC powered|USB powered):'|\
    'thermalservice:Thermal Status|mThermalStatus') return 0 ;;
  esac
  # The remaining allowed alternatives are plain Radio names or the existing package/uid variables.
  # A metacharacter, empty alternative or optional group cannot serve as a Radio name.
  while :; do
    part=${pattern%%|*}
    [[ $part =~ $radio_pattern ]] || return 1
    [[ $pattern == *'|'* ]] || return 0
    pattern=${pattern#*|}
  done
}

filtered_pipeline() { # quoted command tail after the read command word
  local body=$1 service=$2 pipe options pattern narrow=0
  # Before the pipe, allow only ordinary arguments to the read. The stages consume the entire rest of the command.
  [[ ${body%%|*} =~ ^[[:alnum:][:blank:]_./:\$\{\}-]*$ ]] || return 1
  pipe=${body#"${body%%|*}"}
  while [[ $pipe =~ $grep_stage ]]; do
    pipe=${pipe#"${BASH_REMATCH[0]}"}
    options=${BASH_REMATCH[1]}
    pattern=${BASH_REMATCH[5]}
    pattern=${pattern#\'}; pattern=${pattern%\'}
    [[ -z $pipe || $pipe == '|'* ]] || return 1
    [[ $options =~ $count_flag ]] || narrow_pattern "$service" "$pattern" || continue
    narrow=1
  done
  [[ -z $pipe && $narrow == 1 ]]
}

reads_ok() { # one line; 0 when every read in it has an allowed shape
  local l=$1 pre rest a t quote body service case_read
  [[ $l =~ bugreport ]] && return 1
  # radio_log filters AndroidRuntime on the phone; the stand-in assertions above check what leaves it.
  [[ $l == '  "${adb[@]}" shell "logcat -d -v time -s $* AndroidRuntime | ${filter//PKG/$pkg}"' ]] && return 0
  # Match the known case bodies literally and keep checking the rest of the line for other reads.
  for case_read in \
    'shell "d=\$(dumpsys audio) || exit 0; case \"\$d\" in *Radio*) echo yes ;; esac"' \
    'shell "d=\$(dumpsys audio) || { echo AUDIO_DUMP_FAILED; exit 0; }; case \"\$d\" in *RecordActivityMonitor*) ;; *) echo NO_RECORDING_RECORD; exit 0 ;; esac; echo READ_OK; printf '\''%s\n'\'' \"\$d\" | grep -E '\''pack(age)?:$package([^.A-Za-z0-9_]|\$)|uid:$uid([^0-9]|\$)'\''"'; do
    l=${l//"$case_read"/}
  done
  rest=$l
  while [[ $rest =~ (^|[^[:alnum:]_./-])logcat([^[:alnum:]_.-]|$) ]]; do # the word, not a file name
    rest=" ${rest#*"${BASH_REMATCH[0]}"}"
    a=${rest%%[|>;)&]*}
    [[ $a =~ ^\ +-c\ *$ ]] && continue
    [[ $a =~ \ -s\  ]] || return 1
    for t in ${a#* -s }; do # one word per tag
      t=${t//[\"\']/}
      [[ $t =~ $radio_tags ]] || return 1
    done
  done
  pre=""; rest=$l
  while [[ $rest =~ $reads ]]; do
    a=${BASH_REMATCH[1]}
    pre="$pre${rest%%"$a"*}$a"; rest=${rest#*"$a"}
    rest=${rest#"${rest%%[![:blank:]]*}"}
    if [[ $pre =~ $quoted_shell ]]; then
      quote=${BASH_REMATCH[3]}
      [[ $rest == *"$quote"* ]] || return 1
      body=${rest%%"$quote"*}
      service=""
      [[ $a == dumpsys ]] && service=${body%%[[:blank:]|]*}
      filtered_pipeline "$body" "$service" || return 1
      rest=${rest#*"$quote"}
    elif [[ $a == dumpsys && $pre =~ (shell|exec-out)[[:blank:]]+dumpsys$ ]]; then
      [[ $rest =~ ^(package|activity\ services|activity\ processes)\ +\"\$\{?(package|pkg)\}?\"\ *($|\||\)|&&) ]] || return 1
    else
      return 1
    fi
  done
  return 0
}
unfiltered_reads() {
  local f n l
  for f in "$@"; do
    awk '{ if (c != "") line = c " " $0; else { line = $0; start = FNR } }
         /\\$/ { c = substr(line, 1, length(line) - 1); next }
         { c = ""; print start ":" line }' "$f" |
      while IFS= read -r l; do
        n=${l%%:*}; l=${l#*:}
        [[ $l =~ ^[[:space:]]*# ]] && continue
        [[ $l =~ dumpsys|logcat|bugreport|$reads ]] || continue
        [[ $l =~ (^|[^[:alnum:]_])(adb|ADB)([^[:alnum:]_]|$)|shell|exec-out ]] || continue
        reads_ok "$l" || echo "$f:$n:$l"
      done
  done
}
# The guard itself, on lines that must fail it (one per shape it catches) and lines that must pass.
mkdir -p "$work/guard"
cat >"$work/guard/bad.sh" <<'BAD'
"${adb[@]}" shell "logcat -d -v time" | grep -E "Radio|AndroidRuntime"
"${adb[@]}" logcat -d -v time "*:W"
"${adb[@]}" logcat -d -s "*:W"
"${adb[@]}" logcat -d -v time -s RadioCall AndroidRuntime
"${adb[@]}" shell dumpsys window | grep isKeyguardShowing
"${adb[@]}" shell dumpsys power | grep mWakefulness
"${adb[@]}" shell dumpsys connectivity | grep -c WIFI
"${adb[@]}" shell dumpsys activity activities | grep topResumedActivity
"${adb[@]}" shell dumpsys jobscheduler "$package" | grep -A3 "$package"
"${adb[@]}" shell dumpsys thermalservice | grep Status
"${adb[@]}" shell dumpsys battery | grep level
"${adb[@]}" shell "dumpsys battery"
"${adb[@]}" exec-out dumpsys audio
"${adb[@]}" shell dumpsys package | grep "$package"
"${adb[@]}" shell \
  dumpsys window | grep isKeyguardShowing
"${adb[@]}" shell sh -c "dumpsys window"
"${adb[@]}" shell "dumpsys window | grep isKeyguardShowing; dumpsys power"
adb -s "$serial" logcat -d
$ADB shell dumpsys window
"${adb[@]}" shell "dumpsys window | cat"
"${adb[@]}" shell "dumpsys window | grep -v nothing"
"${adb[@]}" logcat -d -s RadioCall OtherAppTag
"${adb[@]}" shell dumpsys package "$package" com.example.messenger
"${adb[@]}" bugreport "$out/bugreport.zip"
"${adb[@]}" shell ps -A
"${adb[@]}" shell "ps -A"
"${adb[@]}" shell "dumpsys window | grep -iv nothing"
"${adb[@]}" shell "dumpsys window | grep --invert-match nothing"
"${adb[@]}" shell "logcat"
"${adb[@]}" logcat>"$out/all.log"
"${adb[@]}" shell pm list packages
"${adb[@]}" shell content query --uri content://sms/inbox
"${adb[@]}" shell "cmd notification list"
"${adb[@]}" shell "dumpsys notification | grep -E 'pkg='"
"${adb[@]}" shell "dumpsys notification | grep -Eo 'pkg=[^ ]+'"
"${adb[@]}" shell "dumpsys notification | grep -o 'pkg=[a-z.]*'"
"${adb[@]}" shell "dumpsys notification | grep -o '.*'"
"${adb[@]}" shell "pm list packages | grep -o '.*'"
"${adb[@]}" shell "dumpsys window | grep -E 'mCurrentFocus'"
"${adb[@]}" shell "dumpsys activity activities | grep -A40 Radio"
"${adb[@]}" shell "dumpsys audio | grep -e Radio -e ."
"${adb[@]}" shell "dumpsys notification | grep -E 'Radio|android.text'"
"${adb[@]}" shell "dumpsys notification | grep -E 'Radio|.'"
"${adb[@]}" shell "cmd notification list | grep -E 'cockpitradio|.'"
"${adb[@]}" shell "dumpsys notification | grep -eRadio -e."
"${adb[@]}" shell "dumpsys notification | grep --regexp=Radio --regexp=."
"${adb[@]}" shell "dumpsys notification | grep -e Radio --regexp ."
"${adb[@]}" shell "dumpsys window | grep -E 'mCurrentFocus|level'"
"${adb[@]}" shell "dumpsys battery | grep -E 'status|.'"
"${adb[@]}" shell "dumpsys window | grep -E '(isKeyguardShowing|.)='"
"${adb[@]}" shell "dumpsys notification | grep -E '(Radio)?'"
"${adb[@]}" shell "dumpsys notification | grep Radio ."
"${adb[@]}" shell "dumpsys notification | grep -E 'Radio
${adb[@]}" shell "dumpsys notification | grep Radio | grep -A2 ."
"${adb[@]}" shell "dumpsys window | grep level"
"${adb[@]}" shell "dumpsys window | grep -E 'isKeyguardShowing'; cat synthetic.txt"
"${adb[@]}" shell "d=\$(dumpsys notification); case \"\$d\" in *) echo \"\$d\" ;; esac"
"${adb[@]}" shell "d=\$(dumpsys audio) || exit 0; case \"\$d\" in *Radio*) echo yes ;; esac" && adb shell dumpsys window
"${adb[@]}" shell 'cmd notification list'
"${adb[@]}" shell dumpsys
"${adb[@]}" shell "dumpsys"
"${adb[@]}" shell ps
"${adb[@]}" shell 'ps'
BAD
cat >"$work/guard/good.sh" <<'GOOD'
"${adb[@]}" logcat -c
"${adb[@]}" logcat -d -v time -s RadioTurnProof
"${adb[@]}" logcat -d -s CockpitRadioOutbox:I | grep -q "Delivered the queue"
"${adb[@]}" shell "dumpsys window | grep -E 'isKeyguardShowing'" | tr -d '\r'
"${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName
"${adb[@]}" shell dumpsys activity services "$pkg" | grep -q CallService
"${adb[@]}" shell dumpsys activity services "$package" \
  | grep -E 'ServiceRecord|isForeground'
"${adb[@]}" shell "d=\$(dumpsys audio) || exit 0; case \"\$d\" in *Radio*) echo yes ;; esac"
"${adb[@]}" shell "ps -A | grep $package"
"${adb[@]}" shell "dumpsys notification | grep -c $package"
"${adb[@]}" shell "dumpsys notification | grep -c -E 'android.text'"
"${adb[@]}" shell "dumpsys notification | grep -E -c 'android.text'"
"${adb[@]}" shell "dumpsys window | grep -Eo 'isKeyguardShowing=(true|false)'"
"${adb[@]}" shell "dumpsys activity activities | grep -m1 topResumedActivity | grep -c $package"
"${adb[@]}" shell "dumpsys notification | grep -E 'RadioCall|RadioBench'"
"${adb[@]}" shell "dumpsys notification | grep -eRadioCall"
"${adb[@]}" shell "dumpsys notification | grep --regexp=RadioCall"
"${adb[@]}" shell "dumpsys notification | grep --regexp RadioCall"
"${adb[@]}" shell 'ps -A | grep cockpitradio'
# "${adb[@]}" shell dumpsys window   (a comment)
step "PROOF: dumpsys activity services while locked"
GOOD
# Compare line numbers so two wrong verdicts cannot cancel each other out in a count.
check "guard: every unfiltered read fails it, one line per shape" \
  "$(awk 'prev !~ /\\$/ {print NR} {prev=$0}' "$work/guard/bad.sh" | paste -sd , -)" \
  "$(unfiltered_reads "$work/guard/bad.sh" | cut -d: -f2 | paste -sd , -)"
check "guard: the filtered shapes pass it" "" "$(unfiltered_reads "$work/guard/good.sh")"

if scripts=$(cd "$here/../.." && git ls-files 'app/proof/*.sh' 'docs/proof/*.sh' 'tools/*.sh' 2>/dev/null) && [ -n "$scripts" ]; then
  scripts=$(grep -v -e '/test-' -e 'stand-in-phone.sh' -e '/fake-' <<<"$scripts")
  check "guard: found the proof scripts" yes "$([ "$(wc -l <<<"$scripts")" -ge 10 ] && echo yes || echo no)"
  # shellcheck disable=SC2086  # one word per script path
  check "no proof script reads the phone unfiltered (other apps' lines or dumps on bjslab)" "" "$(cd "$here/../.." && unfiltered_reads $scripts)"
else
  check "guard: found the proof scripts (needs a git checkout)" "a list of scripts" "nothing"
fi

if [ "$failed" -eq 0 ]; then echo "all passed"; else echo "$failed failed"; exit 1; fi
