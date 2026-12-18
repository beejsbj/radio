#!/usr/bin/env bash
# Install a debug build of Radio on the phone and, optionally, give it its device key.
#
#   app/install-on-phone.sh APK [KEYFILE]
#
# Run it on bjslab, under the phone lock:
#   flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/install-on-phone.sh APK KEYFILE
#
# The key goes from KEYFILE into the app's private files directory through `run-as`, which only
# works on debug builds. The app moves it into its keystore-backed vault on start and deletes the
# file; this script then checks the file is gone. The key is never printed. Delete KEYFILE yourself
# once the app has it; BWS keeps the copy of record (COCKPIT_RADIO_DEVICE_KEY).
set -euo pipefail

apk=${1:?usage: install-on-phone.sh APK [KEYFILE]}
keyfile=${2:-}
serial=${ANDROID_SERIAL:-$("$(dirname "$0")/../tools/local-config.sh" radio.adbSerial)}
package=dev.burooj.cockpitradio
activity=$package/.MainActivity
adb=(adb -s "$serial")

# Nothing in Radio plays sound yet, but keep media silent before anything starts.
"${adb[@]}" shell cmd media_session volume --stream 3 --set 0
"${adb[@]}" shell cmd media_session volume --stream 3 --get | grep -q 'volume is 0' \
  || { echo "media volume is not 0; stopping" >&2; exit 1; }

"${adb[@]}" install -r "$apk"

if [[ -n $keyfile ]]; then
  [[ -s $keyfile ]] || { echo "no key in $keyfile" >&2; exit 1; }
  "${adb[@]}" shell am force-stop "$package"
  # Whatever happens after this point, a drop file still in the app's folder is taken out again (T-265):
  # a failed exec-in can leave part of the key there, and a failed `am start` leaves all of it.
  drop_cleanup() { "${adb[@]}" shell run-as "$package" rm -f files/provision.key >/dev/null 2>&1 || true; }
  trap drop_cleanup EXIT
  # One argument holding the whole line, quotes and all: adb joins its arguments with spaces and the phone's
  # shell may parse the line again, which would split the `&&` chain at `sh -c mkdir` (T-256, as in
  # app/proof/private-files.sh). The test's stand-in adb assumes it does; whether a real exec-in does is only
  # known on the phone (T-256's recipe). The key goes in on stdin, never on the command line, and `umask 077`
  # runs inside run-as, so the file is 600 whatever this shell's umask is.
  "${adb[@]}" exec-in "run-as $package sh -c 'mkdir -p files && umask 077 && cat > files/provision.key'" < "$keyfile"
  "${adb[@]}" shell am start -W -n "$activity" >/dev/null
  # Is the drop file there? 0 yes, 1 no, 2 the look itself failed (run-as refused, say). A look that failed
  # is never read as "gone" (T-241, T-265): only the phone's own "No such file" counts as gone.
  drop_state() {
    local listing
    listing=$("${adb[@]}" shell run-as "$package" ls files/provision.key 2>&1) || true
    case $listing in
      *"No such file"*) return 1 ;;
      files/provision.key) return 0 ;;
      *) echo "could not look for the drop file, so cannot say the key was imported: ${listing:-no output}" >&2
         return 2 ;;
    esac
  }
  imported=
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    state=0; drop_state || state=$?
    if [[ $state == 1 ]]; then
      imported=1
      echo "key imported: the app took the key and deleted the drop file"
      break
    fi
    [[ $state == 2 ]] && exit 1
    sleep 1
  done
  if [[ -z $imported ]]; then
    "${adb[@]}" shell run-as "$package" rm -f files/provision.key
    echo "the app did not import the key; removed the drop file" >&2
    exit 1
  fi
  "${adb[@]}" shell run-as "$package" ls shared_prefs | grep -q . \
    || { echo "the app holds no stored key" >&2; exit 1; }
fi

echo "installed $("${adb[@]}" shell dumpsys package "$package" | grep -m1 versionName | tr -d ' ')"
