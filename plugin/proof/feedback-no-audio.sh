#!/usr/bin/env bash
# T-214: prove the feedback intake's store holds no audio. Lists every file that is, or might be,
# audio: by name (any audio or video extension), and by content (anything that is not a JSON record).
# Exits 0 and prints "no audio" only when there is none. Never prints a record's contents.
#
#   plugin/proof/feedback-no-audio.sh ~/.hermes/plugin-data/cockpit/feedback
set -euo pipefail
store="${1:?usage: feedback-no-audio.sh STORE_DIR}"
[ -d "$store" ] || { echo "no store at $store (nothing stored yet)"; echo "no audio"; exit 0; }

by_name="$(find "$store" -type f \( -iname '*.wav' -o -iname '*.mp3' -o -iname '*.ogg' -o -iname '*.opus' \
  -o -iname '*.flac' -o -iname '*.m4a' -o -iname '*.aac' -o -iname '*.amr' -o -iname '*.pcm' -o -iname '*.raw' \
  -o -iname '*.webm' -o -iname '*.3gp' -o -iname '*.mp4' \) -print)"
not_json="$(find "$store" -type f ! -name '*.json' -print)"
by_content=""
while IFS= read -r -d '' f; do
  # Each record is one JSON object; anything else is reported by name only.
  python3 -I -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$f" 2>/dev/null || by_content+="$f"$'\n'
done < <(find "$store" -type f -name '*.json' -print0)

files="$(find "$store" -type f | wc -l | tr -d ' ')"
if [ -n "$by_name$not_json$by_content" ]; then
  echo "AUDIO OR NON-RECORD FILES FOUND in $store:"
  printf '%s\n' "$by_name" "$not_json" "$by_content" | sed '/^$/d' | sort -u
  exit 1
fi
echo "$files record file(s) in $store, all JSON; no audio files"
echo "no audio"
