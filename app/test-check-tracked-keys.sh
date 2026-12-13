#!/usr/bin/env bash
# Tests for app/check-tracked-keys.sh (T-233): the guard that refuses a build while git tracks a signing key.
#   app/test-check-tracked-keys.sh
#   CHECK_SCRIPT=/path/to/a/mutant.sh app/test-check-tracked-keys.sh    # run the same tests against another copy
# Exit codes of the guard: 0 fine (or not a git checkout), 1 a key is tracked, 2 it couldn't look.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
script="${CHECK_SCRIPT:-$here/check-tracked-keys.sh}"
work="$(mktemp -d)" || { echo "can't make a temporary directory" >&2; exit 1; }
trap 'rm -rf "${work:?}"' EXIT
fails=0
check() { # name expected actual
  if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected [$2], got [$3]"; fails=$((fails + 1)); fi
}
# tracked NAME...: a fresh repository that tracks exactly these files. Runs the guard, leaves its stderr in
# $work/err and prints its exit status. Each call makes its own directory: this function runs inside $(...),
# so a counter kept in a variable would never advance, and every call would share one repository.
tracked() {
  local repo
  repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1
  git init -q "$repo"
  for f in "$@"; do mkdir -p "$repo/$(dirname "$f")"; echo x > "$repo/$f"; done
  git -C "$repo" add -f . >/dev/null 2>&1
  [ "$(git -C "$repo" ls-files -z | tr -cd '\0' | wc -c | tr -d ' ')" -eq "$#" ] || echo "SETUP: the repository doesn't track what was asked" >&2
  "$script" "$repo" 2>"$work/err"; echo $?
}

check "a clean repository passes" 0 "$(tracked src/Main.kt README.md)"
check "names that only look like keys pass" 0 "$(tracked keystore.txt notes.pem.md docs/jks-howto.md 'a/pkcs12 notes' monkey.keys)"
for f in app/debug.keystore Release.JKS k.pkcs12 deep/dir/Signing.P12 old.pfx store.bks cert.pem server.key Dir/SERVER.KEY; do
  check "tracked $f is refused" 1 "$(tracked "$f")"
done
check "a non-ASCII name is refused" 1 "$(tracked 'dé.keystore')"
check "a name with a space is refused" 1 "$(tracked 'my key.jks')"
check "a name with a newline is refused" 1 "$(tracked $'a\nb.keystore')"
check "a name with a trailing space is refused" 1 "$(tracked 'trail.jks ')"
check "a name with trailing spaces and a tab is refused" 1 "$(tracked $'trail.pem \t ')"
check "the Daytona staging folder is refused, whatever the file is called" 1 "$(tracked signing/debug-key.bin)"
check "a nested staging folder too" 1 "$(tracked app/signing/anything)"
check "tracked old.jceks is refused" 1 "$(tracked old.jceks)"
check "tracked k.PK12 is refused" 1 "$(tracked k.PK12)"
check "tracked AuthKey_ABC.p8 is refused" 1 "$(tracked ios/AuthKey_ABC.p8)"
check "a folder that only starts with signing passes" 0 "$(tracked signing-notes/readme.md)"

# The message names the file, and says what to do.
tracked 'dé.keystore' >/dev/null
grep -q "dé.keystore" "$work/err"; check "the message names the file, unquoted" 0 "$?"
grep -q "git rm --cached" "$work/err"; check "and says what to do" 0 "$?"

# Only the bad file is named.
tracked ok.txt bad.keystore >/dev/null
grep -q "ok.txt" "$work/err"; check "the clean file isn't named" 1 "$?"
grep -q "bad.keystore" "$work/err"; check "the bad file is" 0 "$?"

# Not a git checkout (a Daytona upload): skipped.
mkdir "$work/plain"
"$script" "$work/plain" >/dev/null 2>&1; check "no git checkout: skipped" 0 "$?"

# Fail closed: when it can't look, it says so and refuses, rather than passing.
repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"; echo x > "$repo/a"; git -C "$repo" add a
printf 'not an index' > "$repo/.git/index"
"$script" "$repo" >/dev/null 2>"$work/err"; check "a corrupt index fails closed" 2 "$?"
grep -qi "couldn't check\|could not check" "$work/err"; check "and says it couldn't check" 0 "$?"

repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"
nogit="$(mktemp -d "${work:?}/bin.XXXXXX")" || exit 1
for tool in dirname tr; do ln -s "$(command -v $tool)" "$nogit/$tool"; done
PATH="$nogit" "$(command -v bash)" "$script" "$repo" >/dev/null 2>"$work/err"; check "a checkout with no git installed fails closed" 2 "$?"
grep -q "git isn.t installed" "$work/err"; check "and says git isn't installed, not a stray command error" 0 "$?"
PATH="$nogit" "$(command -v bash)" "$script" "$work/plain" >/dev/null 2>&1; check "no git installed and no checkout: skipped" 0 "$?"

# --- Where the guard is run from, and how git is told where the checkout is. Git decides what is a repository; the
# guard skips only when git says it isn't one and there is no .git entry of any kind. Everything else fails closed.
commit_all() { git -C "$1" -c user.name=t -c user.email=t@t commit -q -m c; }

# A key tracked under app/, checked from app/ (Gradle's root is app/), and one tracked at the top, checked from app/.
repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"; mkdir "$repo/app"; echo x > "$repo/app/debug.keystore"; git -C "$repo" add -f .
"$script" "$repo/app" >/dev/null 2>&1; check "a key tracked under app/, guard run from app/" 1 "$?"
repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"; mkdir "$repo/app"; echo x > "$repo/root.keystore"; echo y > "$repo/app/ok.txt"; git -C "$repo" add -f .
"$script" "$repo/app" >/dev/null 2>"$work/err"; check "a key tracked at the top, guard run from app/" 1 "$?"
grep -q "root.keystore" "$work/err"; check "and named" 0 "$?"

# A git worktree: .git there is a file.
repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"; echo x > "$repo/k.pem"; git -C "$repo" add -f k.pem; commit_all "$repo"
git -C "$repo" worktree add -q "$work/wt" -b other 2>/dev/null
[ -f "$work/wt/.git" ] || echo "SETUP: the worktree has no .git file" >&2
"$script" "$work/wt" >/dev/null 2>&1; check "a key tracked in a git worktree" 1 "$?"
mkdir -p "$work/wt/sub"; "$script" "$work/wt/sub" >/dev/null 2>&1; check "and from a folder inside the worktree" 1 "$?"

# A key tracked inside a submodule.
inner="$(mktemp -d "${work:?}/inner.XXXXXX")" || exit 1; git init -q "$inner"; echo x > "$inner/in.jks"; git -C "$inner" add -f in.jks; commit_all "$inner"
repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"; echo x > "$repo/a.txt"; git -C "$repo" add a.txt; commit_all "$repo"
git -C "$repo" -c protocol.file.allow=always submodule add -q "$inner" libs/inner >/dev/null 2>&1
[ -f "$repo/libs/inner/in.jks" ] || echo "SETUP: the submodule isn't checked out" >&2
"$script" "$repo" >/dev/null 2>"$work/err"; check "a key tracked inside a submodule" 1 "$?"
grep -q "libs/inner/in.jks" "$work/err"; check "and named with its path" 0 "$?"

# GIT_DIR and GIT_WORK_TREE with no .git entry in the work tree: git knows the checkout, so the guard must too.
gd="$(mktemp -d "${work:?}/gitdir.XXXXXX")" || exit 1; wt="$(mktemp -d "${work:?}/tree.XXXXXX")" || exit 1
git --git-dir="$gd" --work-tree="$wt" init -q; echo x > "$wt/secret.keystore"; GIT_DIR="$gd" GIT_WORK_TREE="$wt" git add -f secret.keystore
GIT_DIR="$gd" GIT_WORK_TREE="$wt" "$script" "$wt" >/dev/null 2>&1; check "GIT_DIR and GIT_WORK_TREE set, no .git entry: a tracked key is refused" 1 "$?"
mkdir "$work/elsewhere"; GIT_DIR="$gd" "$script" "$work/elsewhere" >/dev/null 2>&1; check "GIT_DIR set alone, from a folder outside the tree: git still finds the checkout, and the key is refused" 1 "$?"
GIT_DIR="$work/no-such-gitdir" "$script" "$work/plain" >/dev/null 2>&1; check "GIT_DIR pointing nowhere: fails closed, not skipped" 2 "$?"

# A .git entry that git can't use is not "no repository".
mkdir "$work/dangling"; ln -s "$work/no-such-place" "$work/dangling/.git"
"$script" "$work/dangling" >/dev/null 2>"$work/err"; check "a dangling .git symlink fails closed" 2 "$?"
grep -q "couldn't check\|Couldn't check" "$work/err"; check "and says it couldn't check" 0 "$?"
mkdir -p "$work/dangling/sub"; "$script" "$work/dangling/sub" >/dev/null 2>&1; check "a dangling .git symlink in a parent folder too" 2 "$?"
mkdir "$work/emptygit"; echo > "$work/emptygit/.git"
"$script" "$work/emptygit" >/dev/null 2>&1; check "a .git file that isn't a gitfile fails closed" 2 "$?"

# No temporary directory: it can't work, and says so (mktemp is replaced by one that fails, so this is the same on every OS).
repo="$(mktemp -d "${work:?}/repo.XXXXXX")" || exit 1; git init -q "$repo"
failbin="$(mktemp -d "${work:?}/bin.XXXXXX")" || exit 1
for tool in git tr dirname grep; do ln -s "$(command -v $tool)" "$failbin/$tool"; done
printf '#!/bin/sh\nexit 1\n' > "$failbin/mktemp"; chmod +x "$failbin/mktemp"
PATH="$failbin" "$(command -v bash)" "$script" "$repo" >/dev/null 2>"$work/err"; check "no temporary directory fails closed" 2 "$?"
grep -q "temporary directory" "$work/err"; check "and says so" 0 "$?"

# No temporary directory and no checkout at all (a plain upload, GNU mktemp with a bad TMPDIR): skipped, because
# the temporary directory is made only after the guard has decided there is a checkout.
mkdir "$work/upload"
PATH="$failbin" "$(command -v bash)" "$script" "$work/upload" >/dev/null 2>"$work/err"; check "no temporary directory, no checkout: skipped" 0 "$?"

# The guard matches git's English "not a git repository", so it must run git with LC_ALL=C. A git that answers in
# German whenever LC_ALL isn't C stands in for a translated git (this Mac's git has no translations).
localebin="$(mktemp -d "${work:?}/locale.XXXXXX")" || exit 1
real_git="$(command -v git)"
for tool in tr dirname grep; do ln -s "$(command -v $tool)" "$localebin/$tool"; done
cat > "$localebin/git" <<GIT
#!/bin/sh
if [ "\${LC_ALL:-}" != C ]; then echo "fatal: kein Git-Repository (oder irgendein Elternverzeichnis): .git" >&2; exit 128; fi
exec "$real_git" "\$@"
GIT
chmod +x "$localebin/git"
mkdir "$work/upload2"
LANG=de_DE.UTF-8 LC_ALL=de_DE.UTF-8 PATH="$localebin:$PATH" "$script" "$work/upload2" >/dev/null 2>&1; check "a translated git still reads as 'no checkout' (runs git with LC_ALL=C)" 0 "$?"

[ "$fails" -eq 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
