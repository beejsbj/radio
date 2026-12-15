#!/usr/bin/env bash
# Looking into Radio's private files over adb, for the proof scripts (T-241). Source it; it needs
# `adb` (an array: the adb command with its serial) and `package` set.
#
# adb joins its arguments with spaces and hands the line to the phone's shell, which parses it
# again. A command with its own quotes therefore has to arrive as ONE argument holding the quotes
# (`adb shell "run-as $package sh -c '...'"`); passed as separate arguments the quotes are lost, the
# phone's shell splits the line at the pipe and `||` itself, and `run-as` runs only the first word.

# Print the sizes of what Radio keeps on the phone: the models, and the top of its files folder.
private_files_summary() {
  "${adb[@]}" shell "run-as $package sh -c 'du -sk files/models 2>/dev/null; ls files 2>/dev/null'" || true
}

# The audio extensions the check looks for, in any case.
AUDIO_EXTENSIONS='wav|pcm|mp3|m4a|mp4|ogg|opus|aac|amr|3gp|flac|webm|caf|aif|aiff|wma'

# The one audio Radio keeps on purpose (T-219, exempted by T-347): its cues, rendered by its own speech engine from
# fixed words, never anyone's voice. Only a .wav directly in files/cues/; one deeper, or another kind, still fails.
CUE_FILES='^files/cues/[^/]+\.wav$'

# Succeed, printing "no audio files", only when the files folder was listed, something was in it,
# and none of what was listed is audio. Anything else fails, and a failed look is never a pass:
#  - adb failing, or any line that isn't a path under files/ or cache/ (a `run-as:` error whose exit
#    status was lost on the way back, a `find:` error), is a failure;
#  - an empty listing is a failure: the proof saw nothing;
#  - a missing files folder is a failure, but a missing cache folder is not: a fresh install has none;
#  - Radio's own cues ([CUE_FILES]) are not counted as audio.
# The folders are listed one by one so that a missing cache can be told from a refused run-as.
check_no_audio_files() {
  local listing
  if ! listing=$("${adb[@]}" shell "run-as $package sh -c 'test -d files || { echo \"no files folder\" >&2; exit 3; }; find files -type f; if test -d cache; then find cache -type f; fi'" 2>&1); then
    echo "FAIL: couldn't list Radio's private files: $listing"
    return 1
  fi
  listing=$(printf '%s\n' "$listing" | tr -d '\r')
  local odd
  odd=$(printf '%s\n' "$listing" | grep -Ev '^(files|cache)/|^$' || true)
  if [ -n "$odd" ]; then
    echo "FAIL: the listing has lines that aren't files:"
    echo "$odd"
    return 1
  fi
  local count
  count=$(printf '%s\n' "$listing" | grep -c . || true)
  if [ "$count" -eq 0 ]; then
    echo "FAIL: no files were listed, so the check saw nothing"
    return 1
  fi
  local audio
  audio=$(printf '%s\n' "$listing" | grep -Ei "\\.($AUDIO_EXTENSIONS)\$" | grep -Ev "$CUE_FILES" || true)
  if [ -n "$audio" ]; then
    echo "FAIL: audio on the phone:"
    echo "$audio"
    return 1
  fi
  local cues
  cues=$(printf '%s\n' "$listing" | grep -Ec "$CUE_FILES" || true)
  echo "no audio files ($count files listed; $cues of them Radio's own cues, allowed)"
}
