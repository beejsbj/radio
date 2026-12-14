#!/usr/bin/env bash
# Publish a built Radio APK to the plugin, so the app's "Check for updates" finds it (T-235).
#
#   plugin/publish-app.sh app/app/build/outputs/apk/debug/app-debug.apk
#   plugin/publish-app.sh APK "one-line summary"      # default: the HEAD commit's subject
#
# Run it from a checkout of the commit the APK was built from (after a merge: main), on bjslab.
# It reads versionCode and versionName out of the APK itself (aapt2), takes the SHA from HEAD, and
# refuses an APK whose version name doesn't carry that SHA, so a stale build can't be published as
# the new one. It also refuses an APK that isn't dev.burooj.cockpitradio, or isn't signed with the shared
# debug key (T-233): Android would refuse such an APK as an update, after the phone had downloaded it.
# The signer's SHA-256 digest is public (it is in every APK); COCKPIT_SIGNER_SHA256 overrides it, for a
# key Burooj has rotated. It copies the APK and its metadata to ~/.hermes/plugin-data/cockpit/app/ (override with
# COCKPIT_APP_DIR); the running plugin serves from there, so no restart is needed.
# It also refuses an APK whose baked-in backend URL (assets/cockpit-backend-url.txt) is the placeholder, or
# isn't this machine's cockpit.backendUrl (tools/local-config.sh, T-274): that Radio could never reach its backend.
# Then check: curl -H "Authorization: Bearer $(cat KEYFILE)" "$(tools/local-config.sh cockpit.backendUrl)/app/latest"
set -euo pipefail
apk="${1:?path to the APK}"
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here" && git rev-parse --show-toplevel)"
sha="$(git -C "$repo" rev-parse HEAD)"
summary="${2:-$(git -C "$repo" log -1 --format=%s)}"

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/home/admin/android-sdk}}"
tool() { # name, env override
  local path="${!2:-}"
  [ -n "$path" ] || path="$(ls -d "$sdk"/build-tools/*/"$1" 2>/dev/null | sort -V | tail -1 || true)"
  echo "$path"
}
aapt2="$(tool aapt2 AAPT2)"
[ -x "$aapt2" ] || { echo "no aapt2: set AAPT2, or ANDROID_HOME to an SDK with build-tools" >&2; exit 1; }
apksigner="$(tool apksigner APKSIGNER)"
[ -x "$apksigner" ] || { echo "no apksigner: set APKSIGNER, or ANDROID_HOME to an SDK with build-tools. Radio won't publish an APK whose signature it can't check." >&2; exit 1; }

badging="$("$aapt2" dump badging "$apk" | sed -n 's/^package: //p' | head -1)"
code="$(sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging")"
name="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")"
[ -n "$code" ] && [ -n "$name" ] || { echo "can't read a version out of $apk (aapt2 said: $badging)" >&2; exit 1; }

package="$(sed -n "s/^name='\([^']*\)'.*/\1/p" <<<"$badging")"
[ "$package" = "dev.burooj.cockpitradio" ] || { echo "$apk is the package '$package', not dev.burooj.cockpitradio. Not published." >&2; exit 1; }

# T-274: the backend URL is a machine-local setting. A build on a host without it carries a placeholder that reaches nothing.
configured="${COCKPIT_BACKEND_URL:-$("$repo/tools/local-config.sh" cockpit.backendUrl)}" \
  || { echo "This machine names no backend (cockpit.backendUrl), so there is nothing to check $apk against. Not published." >&2; exit 1; }
baked="$(python3 -I -c 'import sys, zipfile
try:
    print(zipfile.ZipFile(sys.argv[1]).read("assets/cockpit-backend-url.txt").decode().strip())
except (KeyError, zipfile.BadZipFile, OSError):
    pass' "$apk")"
[ -n "$baked" ] || { echo "$apk doesn't say which backend it was built for (no assets/cockpit-backend-url.txt): built before T-274? Not published." >&2; exit 1; }
case "$baked" in
  *.invalid|*.invalid:*|*.invalid/*) echo "$apk was built with the placeholder backend ($baked): its host had no cockpit.backendUrl. Set it (docs/dev.md, \"Machine-local settings\") and rebuild. Not published." >&2; exit 1 ;;
esac
[ "$baked" = "$configured" ] || { echo "$apk talks to $baked, but this machine's cockpit.backendUrl is $configured. Not published." >&2; exit 1; }

expected="${COCKPIT_SIGNER_SHA256:-8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca}"
# apksigner prints the signer even for an APK it then calls invalid, so its exit status is checked on its own,
# not left to a pipe that would only show a missing line.
signature="$("$apksigner" verify --print-certs "$apk" 2>&1)" || { echo "apksigner says $apk does not verify: ${signature##*$'\n'}. Not published." >&2; exit 1; }
actual="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<<"$signature" | head -1)"
[ -n "$actual" ] || { echo "apksigner couldn't read a signature from $apk (is it signed?). Not published." >&2; exit 1; }
[ "$actual" = "$expected" ] || { echo "$apk is signed with ${actual:0:8}…, not the shared debug key (${expected:0:8}…): Android would refuse it as an update. Build it on a host with the key at ~/.cockpit-radio/debug.keystore (docs/dev.md). Not published." >&2; exit 1; }

dir_args=()
[ -n "${COCKPIT_APP_DIR:-}" ] && dir_args=(--dir "$COCKPIT_APP_DIR")
PYTHONPATH="$here${PYTHONPATH:+:$PYTHONPATH}" exec python3 -m cockpit.appbuild "${dir_args[@]}" publish \
  --apk "$apk" --version-code "$code" --version-name "$name" --sha "$sha" --summary "$summary"
