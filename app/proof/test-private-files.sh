#!/usr/bin/env bash
# Tests for app/proof/private-files.sh (T-241): the audio-files check must fail when it can't look,
# and see audio when there is some. A stand-in `adb` does what the real one does with `shell`:
# join the arguments with spaces and give the line to a shell. A stand-in `run-as` changes into a
# folder standing for the app's data and refuses any other package.
#
#   app/proof/test-private-files.sh
#   LIB=/path/to/another/private-files.sh app/proof/test-private-files.sh   # the same tests on another copy
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
lib="${LIB:-$here/private-files.sh}"
work="$(mktemp -d)" || exit 1
[ -n "$work" ] && [ -d "$work" ] || exit 1
trap 'rm -rf "$work"' EXIT
fails=0
check() { # name expected actual
  if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; fails=$((fails + 1)); fi
}

mkdir -p "$work/bin" "$work/app/files/models" "$work/app/cache"
cat > "$work/bin/adb" <<'SH'
#!/usr/bin/env bash
# adb -s SERIAL shell ARGS...: what the phone's shell receives is the arguments joined by spaces.
[ "$1" = "-s" ] && shift 2
[ "$1" = "shell" ] || exit 2
shift
# FAKE_ADB_LOSE_STATUS=1: the remote command's exit status never comes back, as an adb that predates
# propagating it (or a wrapper) would leave it.
sh -c "$*"; status=$?
[ -n "${FAKE_ADB_LOSE_STATUS:-}" ] && exit 0
exit "$status"
SH
cat > "$work/bin/run-as" <<SH
#!/usr/bin/env bash
if [ "\$1" != "dev.test.radio" ]; then echo "run-as: package not debuggable: \$1" >&2; exit 1; fi
shift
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

# What the check sees under set -e: a no-match grep must not stop it.
out=$(bash -ec 'adb=(adb -s fake); package=dev.test.radio; source "$1"; check_no_audio_files; echo reached' _ "$lib" 2>&1)
case "$out" in *reached*) check "under set -e: a clean listing reaches the end" ok ok ;; *) check "under set -e: a clean listing reaches the end" reached "$out" ;; esac

summary=$(private_files_summary 2>&1)
case "$summary" in
  *files/models*history.txt*) check "the summary lists the model size and the files folder, both as the app" ok ok ;;
  *) check "the summary lists the model size and the files folder, both as the app" "files/models … history.txt" "$summary" ;;
esac

[ "$fails" -eq 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
