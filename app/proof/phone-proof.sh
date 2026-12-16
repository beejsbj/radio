#!/usr/bin/env bash
# T-207's phone proofs: a screenshot of the bot list, and a 30-second screen recording of
# sending "say hi in five words" to Otto while the reply streams in.
#
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/phone-proof.sh OUT_DIR [TEXT [NAME]]
#
# TEXT defaults to "say hi in five words" and NAME, the recording's file name, to otto-reply-streams.
#
# Run it on bjslab. It keeps media volume at zero, records video only (screenrecord has no audio),
# deletes everything it put on the phone, and puts the screen back to sleep. It changes no setting.
# It stops when the phone is locked behind a secure lock screen, since only Burooj can open that.
set -euo pipefail

out=${1:?usage: phone-proof.sh OUT_DIR [TEXT [NAME]]}
text=${2:-say hi in five words}
name=${3:-otto-reply-streams}
mkdir -p "$out"
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
adb=(adb -s "$serial")
here=$(cd "$(dirname "$0")" && pwd)

cleanup() {
  "${adb[@]}" shell rm -f /sdcard/t207-bots.png /sdcard/t207-otto.mp4 /sdcard/t207-ui.xml >/dev/null 2>&1 || true
  "${adb[@]}" shell input keyevent KEYCODE_SLEEP >/dev/null 2>&1 || true
}
trap cleanup EXIT

"${adb[@]}" shell cmd media_session volume --stream 3 --set 0
"${adb[@]}" shell cmd media_session volume --stream 3 --get | tee "$out/volume.txt"


# tap TEXT_OR_DESC: tap the centre of the first on-screen node whose text or content-desc matches;
# "class:NAME" matches a node's class instead.
tap() {
  local xy="" try
  for try in 1 2 3 4 5 6; do
    "${adb[@]}" shell uiautomator dump /sdcard/t207-ui.xml >/dev/null 2>&1 || true
    xy=$("${adb[@]}" exec-out cat /sdcard/t207-ui.xml | python3 "$here/find-node.py" "$1" 2>/dev/null) && break
    xy=""
    sleep 1
  done
  "${adb[@]}" shell rm -f /sdcard/t207-ui.xml
  if [[ -z $xy ]]; then
    "${adb[@]}" exec-out screencap -p > "$out/$name-failed-at-$(echo "$1" | tr -c 'A-Za-z0-9' -).png"
    echo "no node matches '$1' after 6 tries; screenshot saved" >&2
    return 1
  fi
  "${adb[@]}" shell input tap $xy
}

# Wake, start Radio fresh, then dismiss the lock screen over it. Dismissing first and then
# force-stopping the app above it brings the lock screen back. A secure lock screen stays up,
# and the check below stops the run.
"${adb[@]}" shell input keyevent KEYCODE_WAKEUP
sleep 2
"${adb[@]}" shell am force-stop "$package"
"${adb[@]}" shell am start -W -n "$package/.MainActivity" >/dev/null
sleep 2
"${adb[@]}" shell wm dismiss-keyguard || true
sleep 3
if [[ $("${adb[@]}" shell "dumpsys window | grep -c 'isKeyguardShowing=true'" | tr -d '\r') != 0 ]] \
   || [[ $("${adb[@]}" shell "dumpsys activity activities | grep -m1 topResumedActivity | grep -c $package" | tr -d '\r') != 1 ]]; then
  echo "the lock screen is up or Radio is not in front; the device proofs need Burooj to unlock the phone" >&2
  exit 3
fi
"${adb[@]}" shell screencap -p /sdcard/t207-bots.png
"${adb[@]}" pull -q /sdcard/t207-bots.png "$out/bot-list.png"
"${adb[@]}" shell rm -f /sdcard/t207-bots.png

"${adb[@]}" shell screenrecord --time-limit 30 /sdcard/t207-otto.mp4 &
recorder=$!
sleep 2
tap Otto
sleep 2
tap class:android.widget.EditText
"${adb[@]}" shell input text "${text// /%s}"
sleep 1
tap Send
wait "$recorder" || true
sleep 1
"${adb[@]}" pull -q /sdcard/t207-otto.mp4 "$out/$name.mp4"
"${adb[@]}" shell screencap -p /sdcard/t207-bots.png
"${adb[@]}" pull -q /sdcard/t207-bots.png "$out/$name-final.png"
echo "saved to $out"
