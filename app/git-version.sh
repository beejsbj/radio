#!/usr/bin/env bash
# Prints "<versionCode> <short sha>" for the checkout at DIR (default: here). Used by app/build.gradle.kts.
#
# versionCode is the number of commits on main that this build contains: the count at the merge base
# with origin/main (or a local main when there is no origin/main). On main that is HEAD's own count.
# On a branch it is the count where the branch left main, not the branch's own, so a branch build put
# on the phone for a proof never outranks the next build from main. Android refuses to install a lower
# versionCode over a higher one, and the updater offers only a higher one: a build numbered above main's
# would stop Radio updating until main caught up, and it can't be uninstalled (that wipes the models).
# The short sha is always HEAD's, so the version name says which commit the APK really is.
#
# Exit 1: not a git checkout. Exit 3: a shallow clone, whose commit count is the clone's depth, not the
# project's. In both, pass -Pcockpit.versionCode= and -Pcockpit.sha= to the build.
set -uo pipefail
dir="${1:-$(cd "$(dirname "$0")" && pwd)}"
g() { git -C "$dir" "$@"; }

g rev-parse --git-dir >/dev/null 2>&1 || { echo "$dir is not a git checkout" >&2; exit 1; }
if [ "$(g rev-parse --is-shallow-repository 2>/dev/null)" = "true" ]; then
  echo "This is a shallow git clone, so its commit count is not Radio's version. Run 'git fetch --unshallow', or pass -Pcockpit.versionCode=N -Pcockpit.sha=SHA to the build." >&2
  exit 3
fi

base=""
for ref in origin/main main; do
  if g rev-parse --verify -q "$ref^{commit}" >/dev/null; then
    base="$(g merge-base HEAD "$ref" 2>/dev/null)" && [ -n "$base" ] && break
    base=""
  fi
done
[ -n "$base" ] || base=HEAD

echo "$(g rev-list --count "$base") $(g rev-parse --short=7 HEAD)"
