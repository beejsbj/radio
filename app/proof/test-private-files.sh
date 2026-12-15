#!/usr/bin/env bash
# Tests for app/proof/private-files.sh (T-241): the audio-files check must fail when it can't look,
# and see audio when there is some, and (T-256) app/install-on-phone.sh's key drop must reach the app
# whole. A stand-in `adb` does what the real one does with `shell` and with `exec-in`: join the
# arguments with spaces and give the line to a shell (for `exec-in`, with the caller's stdin). Whether
# the real `exec-in` re-parses its line is not known without the phone, so the stand-in assumes it does:
# a command that survives that survives either way. A stand-in `run-as` changes into a folder standing
# for the app's data and refuses any other package. Only a dummy key file is used, never a real key.
#
#   app/proof/test-private-files.sh
#   LIB=/path/to/another/private-files.sh app/proof/test-private-files.sh   # the same tests on another copy
#   INSTALL=/path/to/another/install-on-phone.sh app/proof/test-private-files.sh   # likewise for the install script
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
lib="${LIB:-$here/private-files.sh}"
install_script="${INSTALL:-$here/../install-on-phone.sh}"
# The stand-in tools' messages are matched in English ("No such file"), whatever the caller's locale.
export LC_ALL=C
work="$(mktemp -d)" || exit 1
[ -n "$work" ] && [ -d "$work" ] || exit 1
trap 'rm -rf "${work:?}"' EXIT
fails=0
check() { # name expected actual
  if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; fails=$((fails + 1)); fi
}

mkdir -p "$work/bin" "$work/app/files/models" "$work/app/cache"
cat > "$work/bin/adb" <<'SH'
#!/usr/bin/env bash
# adb -s SERIAL shell ARGS...: what the phone's shell receives is the arguments joined by spaces.
[ "$1" = "-s" ] && shift 2
# FAKE_ADB_LOG: every call's arguments, one per line, so a test can see what went on the command line.
[ -n "${FAKE_ADB_LOG:-}" ] && { echo "--"; printf '%s\n' "$@"; } >> "$FAKE_ADB_LOG"
case "$1" in
  shell)
    shift
    # FAKE_ADB_LOSE_STATUS=1: the remote command's exit status never comes back, as an adb that predates
    # propagating it (or a wrapper) would leave it.
    sh -c "$*"; status=$?
    [ -n "${FAKE_ADB_LOSE_STATUS:-}" ] && exit 0
    exit "$status"
    ;;
  exec-in)  # like shell, with the caller's stdin passed through to the line
    shift
    if [ -n "${FAKE_EXEC_IN_PARTIAL:-}" ]; then
      # The connection drops after five bytes of the key have gone in: the line has run, the status is a failure.
      head -c 5 | sh -c "$*"
      [ -f "$FAKE_PARTIAL_FILE" ] && echo yes > "$FAKE_PARTIAL_MARK"
      exit 1
    fi
    exec sh -c "$*"
    ;;
  install) exit 0 ;;
  *) exit 2 ;;
esac
SH
cat > "$work/bin/run-as" <<SH
#!/usr/bin/env bash
pkg="\$1"
if [ "\$pkg" != "dev.test.radio" ] && [ "\$pkg" != "dev.burooj.cockpitradio" ]; then echo "run-as: package not debuggable: \$pkg" >&2; exit 1; fi
shift
# FAKE_RUNAS_REFUSE_LS: run-as stops letting the caller look (a lost debuggable flag, a locked phone), looks only.
if [ -n "\${FAKE_RUNAS_REFUSE_LS:-}" ] && [ "\$1" = ls ]; then echo "run-as: package not debuggable: \$pkg" >&2; exit 1; fi
cd "$work/app" && exec "\$@"
SH
chmod +x "$work/bin/adb" "$work/bin/run-as"
export PATH="$work/bin:$PATH"

adb=(adb -s fake)
package=dev.test.radio
# shellcheck disable=SC1090
source "$lib"

run() { out=$(check_no_audio_files 2>&1); status=$?; }

echo notes > "$work/app/files/history.txt"
head -c 100 /dev/zero > "$work/app/files/models/model.onnx"
run; check "clean files: passes" 0 "$status"
case "$out" in "no audio files"*) check "clean files: says so" ok ok ;; *) check "clean files: says so" "no audio files..." "$out" ;; esac

touch "$work/app/cache/reply.wav"
run; check "a wav in cache: fails" 1 "$status"
case "$out" in *reply.wav*) check "a wav in cache: names it" ok ok ;; *) check "a wav in cache: names it" "reply.wav" "$out" ;; esac
rm "$work/app/cache/reply.wav"

touch "$work/app/files/models/VOICE.M4A"
run; check "audio deep in files, any case: fails" 1 "$status"
rm "$work/app/files/models/VOICE.M4A"

package=dev.other.app
run; check "a package run-as refuses: fails, not a vacuous pass" 1 "$status"
case "$out" in *"not debuggable"*) check "a refused package: shows why" ok ok ;; *) check "a refused package: shows why" "not debuggable" "$out" ;; esac
package=dev.test.radio

rm -rf "${work:?}/app/files"
run; check "a missing files folder: fails" 1 "$status"
case "$out" in *"no files folder"*) check "a missing files folder: says so" ok ok ;; *) check "a missing files folder: says so" "no files folder" "$out" ;; esac
mkdir -p "$work/app/files/models" "$work/app/cache"
head -c 100 /dev/zero > "$work/app/files/models/model.onnx"

echo notes > "$work/app/files/history.txt"

# A fresh install has no cache folder yet: that is no files there, not a failed look.
rmdir "$work/app/cache"
run; check "no cache folder: still passes" 0 "$status"
mkdir "$work/app/cache"

# A refused run-as whose exit status was lost on the way back is still a failure: its message is in the output.
package=dev.other.app
out=$(FAKE_ADB_LOSE_STATUS=1 check_no_audio_files 2>&1); status=$?
check "run-as refused, exit status lost: fails" 1 "$status"
package=dev.test.radio

# Nothing listed means the proof saw nothing.
mv "$work/app/files" "$work/app/files.keep"; mkdir "$work/app/files"
run; check "an empty listing: fails" 1 "$status"
case "$out" in *"saw nothing"*) check "an empty listing: says so" ok ok ;; *) check "an empty listing: says so" "saw nothing" "$out" ;; esac
rmdir "$work/app/files"; mv "$work/app/files.keep" "$work/app/files"

# Every audio extension, in any case, is found.
for ext in wav pcm mp3 m4a mp4 ogg opus aac amr 3gp flac webm caf aif aiff wma FLAC Webm AIFF; do
  touch "$work/app/cache/sound.$ext"
  run; check "audio .$ext: fails" 1 "$status"
  rm "$work/app/cache/sound.$ext"
done
touch "$work/app/files/notes.wavy" "$work/app/files/wav"
run; check "names that only look like audio (.wavy, a file called wav): pass" 0 "$status"
rm "$work/app/files/notes.wavy" "$work/app/files/wav"

# T-347: Radio's own cues, rendered from fixed words, are allowed; only exactly those.
mkdir -p "$work/app/files/cues/old" "$work/app/cache/cues" "$work/app/files/notcues"
touch "$work/app/files/cues/needs_yes_or_no.wav"
run; check "a cue wav in files/cues: passes" 0 "$status"
case "$out" in *"1 of them Radio's own cues"*) check "a cue wav: counted as a cue" ok ok ;; *) check "a cue wav: counted as a cue" "1 of them Radio's own cues" "$out" ;; esac
for other in files/cues/old/stale.wav files/cues/needs_yes_or_no.mp3 files/cues/LOUD.WAV cache/cues/heard_you.wav files/notcues/x.wav; do
  touch "$work/app/$other"
  run; check "not a cue ($other): fails" 1 "$status"
  rm "$work/app/$other"
done
rm -rf "${work:?}/app/files/cues" "$work/app/cache/cues" "$work/app/files/notcues"

# What the check sees under set -e: a no-match grep must not stop it.
out=$(bash -ec 'adb=(adb -s fake); package=dev.test.radio; source "$1"; check_no_audio_files; echo reached' _ "$lib" 2>&1)
case "$out" in *reached*) check "under set -e: a clean listing reaches the end" ok ok ;; *) check "under set -e: a clean listing reaches the end" reached "$out" ;; esac

# T-256: the key drop in app/install-on-phone.sh, against a stand-in phone. The stand-in `am start` plays the
# app: it takes provision.key into a "vault" (and deletes the drop file), recording the mode the file had.
cat > "$work/bin/cmd" <<'SH'
#!/usr/bin/env bash
case "$*" in *--get*) echo "Stream 3 volume is 0" ;; esac
SH
cat > "$work/bin/am" <<SH
#!/usr/bin/env bash
if [ "\$1" = "start" ] && [ -n "\${FAKE_AM_START_FAIL:-}" ]; then echo "Error: Activity class does not exist." >&2; exit 1; fi
if [ "\$1" = "start" ] && [ -f "$work/app/files/provision.key" ]; then
  stat -c %a "$work/app/files/provision.key" > "$work/app/mode-at-start" 2>/dev/null \
    || stat -f %Lp "$work/app/files/provision.key" > "$work/app/mode-at-start"
  mkdir -p "$work/app/shared_prefs"
  mv "$work/app/files/provision.key" "$work/app/shared_prefs/vault"
fi
exit 0
SH
cat > "$work/bin/dumpsys" <<'SH'
#!/usr/bin/env bash
echo "    versionName=0.1.0+test"
SH
chmod +x "$work/bin/cmd" "$work/bin/am" "$work/bin/dumpsys"
DUMMY_KEY="dummy-key-for-the-test-not-a-secret"
printf '%s' "$DUMMY_KEY" > "$work/dummy.key"
touch "$work/dummy.apk"
export FAKE_ADB_LOG="$work/adb-argv.log" FAKE_PARTIAL_FILE="$work/app/files/provision.key" FAKE_PARTIAL_MARK="$work/partial-written"
reset_phone() {
  rm -rf "${work:?}/app/shared_prefs"
  rm -f "$work/app/files/provision.key" "$work/app/mode-at-start" "$FAKE_ADB_LOG" "$FAKE_PARTIAL_MARK"
}
# The caller's umask is 022 on purpose (T-265): a drop file made 600 must be the script's doing, not the caller's.
install_run() { install_out=$( (umask 022; ANDROID_SERIAL=fake bash "$install_script" "$work/dummy.apk" "$work/dummy.key") 2>&1 ); install_status=$?; }

reset_phone
install_run
check "install-on-phone: the key drop script succeeds" 0 "$install_status"
case "$install_out" in *"key imported"*) check "install-on-phone: reports the key imported" ok ok ;; *) check "install-on-phone: reports the key imported" "key imported" "$install_out" ;; esac
check "install-on-phone: the app received the key whole" "$DUMMY_KEY" "$(cat "$work/app/shared_prefs/vault" 2>/dev/null)"
check "install-on-phone: the drop file was made 600 (umask 077 ran inside run-as, caller's umask 022)" 600 "$(cat "$work/app/mode-at-start" 2>/dev/null)"
case "$install_out" in *"$DUMMY_KEY"*) check "install-on-phone: never prints the key" "no key in output" "key printed" ;; *) check "install-on-phone: never prints the key" ok ok ;; esac
# T-265: the key travels on stdin. The stand-in adb logged every argument it was given; the key is in none.
case "$(cat "$FAKE_ADB_LOG" 2>/dev/null)" in
  *"$DUMMY_KEY"*) check "install-on-phone: the key is in no adb argument" "no key in argv" "key in argv" ;;
  *exec-in*) check "install-on-phone: the key is in no adb argument" ok ok ;;
  *) check "install-on-phone: the key is in no adb argument (the log saw the exec-in call)" "an exec-in call logged" "$(cat "$FAKE_ADB_LOG" 2>/dev/null)" ;;
esac

# T-265: a failure after the drop leaves no key file in the app's folder, wherever it failed.
reset_phone
FAKE_EXEC_IN_PARTIAL=1 install_run
check "install-on-phone: exec-in failing part-way: exits non-zero" 1 "$([ "$install_status" -ne 0 ] && echo 1 || echo 0)"
check "install-on-phone: exec-in failing part-way: a partial key really was written (the test saw it)" yes "$(cat "$FAKE_PARTIAL_MARK" 2>/dev/null)"
check "install-on-phone: exec-in failing part-way: no drop file left" none "$([ -e "$work/app/files/provision.key" ] && echo left || echo none)"
reset_phone
FAKE_AM_START_FAIL=1 install_run
check "install-on-phone: am start failing: exits non-zero" 1 "$([ "$install_status" -ne 0 ] && echo 1 || echo 0)"
check "install-on-phone: am start failing: no drop file left" none "$([ -e "$work/app/files/provision.key" ] && echo left || echo none)"
case "$install_out" in *"key imported"*) check "install-on-phone: am start failing: does not say the key imported" "no such message" "$install_out" ;; *) check "install-on-phone: am start failing: does not say the key imported" ok ok ;; esac

# T-265: when run-as refuses the look, the key is not reported imported (a failed look is never a pass, T-241).
reset_phone
FAKE_RUNAS_REFUSE_LS=1 install_run
check "install-on-phone: run-as refusing the look: exits non-zero" 1 "$([ "$install_status" -ne 0 ] && echo 1 || echo 0)"
case "$install_out" in *"key imported"*) check "install-on-phone: run-as refusing the look: does not say the key imported" "no such message" "$install_out" ;; *) check "install-on-phone: run-as refusing the look: does not say the key imported" ok ok ;; esac
case "$install_out" in *"not debuggable"*|*"could not look"*) check "install-on-phone: run-as refusing the look: says why" ok ok ;; *) check "install-on-phone: run-as refusing the look: says why" "a reason" "$install_out" ;; esac
reset_phone

summary=$(private_files_summary 2>&1)
case "$summary" in
  *files/models*history.txt*) check "the summary lists the model size and the files folder, both as the app" ok ok ;;
  *) check "the summary lists the model size and the files folder, both as the app" "files/models … history.txt" "$summary" ;;
esac

[ "$fails" -eq 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
