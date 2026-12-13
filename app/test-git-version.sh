#!/usr/bin/env bash
# Tests for app/git-version.sh (T-235): what versionCode a build gets, on main and on a branch.
#   app/test-git-version.sh
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/git-version.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fails=0
check() { # name expected actual
  if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; fails=$((fails + 1)); fi
}
git_() { git -C "$1" -c user.name=t -c user.email=t@t "${@:2}"; }
# Each commit gets its own message: identical empty commits made in the same second are the same commit.
commit_no=0
commit() { # dir n
  for _ in $(seq "$2"); do commit_no=$((commit_no + 1)); git_ "$1" commit -q --allow-empty -m "c$commit_no"; done
}
code() { "$script" "$1" 2>/dev/null | cut -d' ' -f1; }

# A remote with 5 commits on main, and a clone of it.
git init -q --bare -b main "$work/remote.git"
git clone -q "$work/remote.git" "$work/a" 2>/dev/null
git_ "$work/a" checkout -q -b main 2>/dev/null
commit "$work/a" 5
git_ "$work/a" push -q origin main
git_ "$work/a" fetch -q origin

check "main counts its own commits" 5 "$(code "$work/a")"

# A branch three commits ahead builds as main's 5, not 8: it must never outrank the next main build.
git_ "$work/a" checkout -q -b t-999-thing
commit "$work/a" 3
check "a branch builds at the commit count where it left main" 5 "$(code "$work/a")"
sha="$("$script" "$work/a" 2>/dev/null | cut -d' ' -f2)"
check "the name still carries the branch's own commit" "$(git_ "$work/a" rev-parse --short=7 HEAD)" "$sha"

# Main moves on by two squash merges; the branch, not rebased, still leaves at 5.
git clone -q "$work/remote.git" "$work/b" 2>/dev/null
commit "$work/b" 2
git_ "$work/b" push -q origin main
git_ "$work/a" fetch -q origin
check "a branch behind main still counts from where it left" 5 "$(code "$work/a")"
git_ "$work/a" checkout -q main && git_ "$work/a" merge -q --ff-only origin/main
check "main after the merges" 7 "$(code "$work/a")"

# Local commits on main that aren't pushed don't count either.
commit "$work/a" 1
check "unpushed commits on main don't count" 7 "$(code "$work/a")"

# With no origin/main, a local main is the reference.
git init -q -b main "$work/c"
commit "$work/c" 4
git_ "$work/c" checkout -q -b feature && commit "$work/c" 2
check "no remote: a local main is the reference" 4 "$(code "$work/c")"

# No main anywhere: the commit count of HEAD.
git init -q -b trunk "$work/d"
commit "$work/d" 3
check "no main at all: HEAD's own count" 3 "$(code "$work/d")"

# A shallow clone can't be counted: refuse, rather than invent a version.
git clone -q --depth 1 "file://$work/remote.git" "$work/s" 2>/dev/null
"$script" "$work/s" >/dev/null 2>"$work/err"; status=$?
check "a shallow clone is refused" 3 "$status"
grep -qi "shallow" "$work/err" && grep -q "cockpit.versionCode" "$work/err"
check "and says what to do" 0 "$?"

# Not a git repository: no answer (Gradle then needs -Pcockpit.versionCode).
mkdir "$work/plain"
"$script" "$work/plain" >/dev/null 2>&1; status=$?
check "not a repository" 1 "$status"

[ "$fails" -eq 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
