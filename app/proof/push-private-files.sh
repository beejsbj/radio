#!/usr/bin/env bash
# Copy the files in SRC_DIR into Radio's private files, as files/DEST (debug builds only, through
# `run-as`). Used for the keyword-spotting bundle (DEST=models_kws) and for T-213's synthetic proof
# audio. Replaces whatever DEST held.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/push-private-files.sh SRC_DIR DEST
set -euo pipefail

src=${1:?usage: push-private-files.sh SRC_DIR DEST}
dest=${2:?usage: push-private-files.sh SRC_DIR DEST}
[[ $dest =~ ^[A-Za-z0-9_-]+$ ]] || { echo "DEST must be a plain directory name" >&2; exit 2; }
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
adb=(adb -s "$serial")
# adb joins a command's words with spaces and hands the line to the phone's shell, so each command
# goes over as one string with the run-as script single-quoted inside it; DEST and file names are
# checked to be plain names first.

"${adb[@]}" shell "run-as $package sh -c 'rm -rf files/$dest && mkdir -p files/$dest'"
for f in "$src"/*; do
  [[ -f $f ]] || continue
  name=$(basename "$f")
  [[ $name =~ ^[A-Za-z0-9._-]+$ ]] || { echo "skipping $name" >&2; continue; }
  "${adb[@]}" exec-in "run-as $package sh -c 'cat > files/$dest/$name'" < "$f"
done
# exec-in can return before the phone has finished writing, so wait until every size matches.
sizes() {
  local f
  for f in "$src"/*; do
    if [[ -f $f && $(basename "$f") =~ ^[A-Za-z0-9._-]+$ ]]; then
      printf '%s %s\n' "$(basename "$f")" "$(wc -c < "$f" | tr -d ' ')"
    fi
  done
}
expected=$(sizes | sort)
for _ in $(seq 1 30); do
  actual=$("${adb[@]}" shell "run-as $package sh -c 'cd files/$dest && for f in *; do echo \$f \$(wc -c < \$f); done'" | tr -d '\r' | sort)
  [[ $actual == "$expected" ]] && break
  sleep 2
done
[[ $actual == "$expected" ]] || { echo "files/$dest does not match $src after 60 s:" >&2; diff <(echo "$expected") <(echo "$actual") >&2; exit 1; }
"${adb[@]}" shell "run-as $package ls -l files/$dest"
