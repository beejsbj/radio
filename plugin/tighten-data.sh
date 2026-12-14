#!/usr/bin/env bash
# Make the plugin's data folder private: folders 700, files 600 (T-257). install.sh runs it.
#
#   plugin/tighten-data.sh ~/.hermes/plugin-data/cockpit
#
# It changes modes and nothing else: no content, no owner, no timestamp, and nothing outside the folder it
# is given (not the folder above it, which other plugins share). It never follows a symlink: a link inside
# the folder is left alone, with whatever it points at, and a data folder that is itself a link is refused
# (a trailing slash does not get past that). A data folder that does not exist yet (a first install) is
# nothing to do.
#
# One entry that cannot be changed does not stop the rest. A file that vanishes meanwhile is skipped, and a
# folder this user does not own is listed and skipped. The exit status is non-zero, after everything it
# could do is done, only when an entry that should have been tightened still is not, or a folder could not
# be read. Safe to run again, at any time: it fixes whatever an older plugin wrote.
#
# Folders get 00700, not 700: GNU chmod keeps a folder's setgid bit when given three or four digits, so a
# 2775 folder (a group-shared one) would end at 2700 and be reported as not tightened.
#
# The gateway runs as the user that owns this folder, so it still reads and writes everything. Only the
# gateway serves it, APK included: ``/cockpit/v0/app/apk`` is the only way the app folder is read.
set -uo pipefail
dir="${1:?usage: tighten-data.sh DATA_FOLDER}"
# "link/", "link//", "link/." and "link/./" all name the link itself: strip them before looking at it.
while :; do
  case "$dir" in
    */) [ "${#dir}" -gt 1 ] || break; dir="${dir%/}" ;;
    */.) dir="${dir%/.}"; [ -n "$dir" ] || dir="/" ;;
    *) break ;;
  esac
done
case "$dir" in
  ..|*/..) echo "tighten-data: $dir names a parent folder; give the data folder itself" >&2; exit 1 ;;
esac
if [ "$dir" = "/" ]; then
  echo "tighten-data: refusing the root folder" >&2
  exit 1
fi
if [ -L "$dir" ]; then
  echo "tighten-data: $dir is a symlink; not touching what it points at" >&2
  exit 1
fi
if [ ! -d "$dir" ]; then
  echo "tighten-data: $dir does not exist yet; nothing to tighten"
  exit 0
fi
me="$(id -u)"
errors="$(mktemp)"
trap 'rm -f "$errors"' EXIT

# -P (the default) never follows a link, and -type d / -type f never match one. A folder is tightened as
# find reaches it, before find reads it, so a folder this user made unreadable is opened up and walked.
# Failures are not read from these passes (a file can vanish between find and chmod); the check below finds
# what is really still wrong.
find "$dir" -type d -user "$me" -exec chmod 00700 {} \; 2>>"$errors" || true
find "$dir" -type f -user "$me" -exec chmod 00600 {} + 2>>"$errors" || true

status=0
left="$(find "$dir" -user "$me" \( -type d ! -perm 700 -o -type f ! -perm 600 \) -print 2>>"$errors")" || true
if [ -n "$left" ]; then
  echo "tighten-data: could not tighten:" >&2
  printf '%s\n' "$left" >&2
  status=1
fi
# What find or chmod reported, minus entries that went away meanwhile.
unread="$(grep -v 'No such file or directory' "$errors" | sort -u || true)"
if [ -n "$unread" ]; then
  echo "tighten-data: some folders could not be read or changed:" >&2
  printf '%s\n' "$unread" >&2
  status=1
fi
foreign="$(find "$dir" ! -type l ! -user "$me" -print 2>/dev/null || true)"
if [ -n "$foreign" ]; then
  echo "tighten-data: not owned by this user, left as they are:" >&2
  printf '%s\n' "$foreign" >&2
fi
echo "tighten-data: folders 700 and files 600 under $dir"
exit "$status"
