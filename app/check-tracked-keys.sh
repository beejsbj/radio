#!/usr/bin/env bash
# Refuses a build while git tracks a signing key (T-233). Used by app/build.gradle.kts (checkNoTrackedKeys).
#
#   app/check-tracked-keys.sh [DIR]
#   exit 0: no key is tracked, or there is no git checkout here at all (a Daytona upload has no .git)
#   exit 1: git tracks a key
#   exit 2: the guard couldn't look (git missing or unhappy, an unreadable index, no temporary directory):
#           it fails closed, because "couldn't look" is not "nothing there"
#
# A tracked key is any file with a key-store extension (.keystore .jks .jceks .pkcs12 .p12 .pk12 .pfx .bks .p8 .pem .key, any
# case, trailing whitespace ignored), or anything under a folder named signing/, which is where docs/dev.md
# tells people to stage the key for Daytona. Names are read NUL-separated, so spaces, newlines and non-ASCII
# characters can't hide a file (plain `git ls-files` quotes those names and the extension no longer matches),
# and submodules are read too.
#
# Git decides what is a checkout (`rev-parse --show-toplevel` honours GIT_DIR, GIT_WORK_TREE, worktrees,
# subfolders). The guard skips only when git says "not a git repository" and nothing looks like one: no GIT_DIR,
# and no `.git` of any kind (folder, file or even a dangling symlink) here or in a parent folder. That scan is a
# second opinion, never the first: a `.git` git can't use is a checkout the guard can't read, so it refuses.
#
# Two environment facts (T-233 review):
#  - GIT_DIR overrides the folder's own .git: with GIT_DIR set, the guard checks the repository GIT_DIR names, not
#    the one in DIR. That is git's rule too, so a build run under GIT_DIR is judged by that repository.
#  - An unusable TMPDIR behaves differently by OS. macOS mktemp falls back to its default temporary folder, so the
#    guard still works; GNU mktemp (Linux, bjslab) refuses, so in a checkout the guard exits 2 ("can't make a
#    temporary directory"). With no checkout it skips either way, because the temporary directory is made only
#    after the guard has decided there is one.
# Not covered (latent: this repo has no submodules): a superproject's key seen from inside a submodule's folder.
set -uo pipefail
export LC_ALL=C   # git's "not a git repository" is matched below; keep it in English

cannot() { echo "Couldn't check whether git tracks a signing key: $1. Fix that, or build from a copy without a .git folder." >&2; exit 2; }

dir="${1:-$(cd "$(dirname "$0")" && pwd)}"
here="$(cd "$dir" 2>/dev/null && pwd -P)" || cannot "can't open $dir"

# Anything that looks like a checkout: GIT_DIR, or a .git entry (even a broken link) here or above.
looks_like_checkout() {
  [ -n "${GIT_DIR:-}" ] && return 0
  local probe="$here"
  while :; do
    if [ -e "$probe/.git" ] || [ -L "$probe/.git" ]; then return 0; fi
    [ "$probe" = "/" ] && return 1
    probe="$(dirname "$probe")"
  done
}

if ! command -v git >/dev/null 2>&1; then
  looks_like_checkout && cannot "git isn't installed"
  exit 0
fi

# Decide first whether there is a checkout at all; only a checkout needs the temporary directory, so a plain upload
# with no .git skips even where mktemp can't work.
if ! top="$(git -C "$here" rev-parse --show-toplevel 2>/dev/null)"; then
  said="$(git -C "$here" rev-parse --show-toplevel 2>&1 | tr '\n' ' ')"
  if [[ "$said" == *"not a git repository"* ]] && ! looks_like_checkout; then exit 0; fi
  cannot "git said: $said"
fi

work="$(mktemp -d)" || cannot "can't make a temporary directory (is TMPDIR usable?)"
trap 'rm -rf "${work:?}"' EXIT

git -C "$top" ls-files -z --recurse-submodules >"$work/listing" 2>"$work/err" || cannot "git said: $(tr '\n' ' ' <"$work/err")"

found=()
while IFS= read -r -d '' file; do
  lower="$(printf '%s' "$file" | tr '[:upper:]' '[:lower:]')"
  lower="${lower%"${lower##*[![:space:]]}"}"
  case "$lower" in
    *.keystore|*.jks|*.pkcs12|*.p12|*.pfx|*.bks|*.jceks|*.pk12|*.p8|*.pem|*.key|signing/*|*/signing/*) found+=("$file");;
  esac
done <"$work/listing"

if [ "${#found[@]}" -gt 0 ]; then
  printf 'Git tracks a signing key:' >&2
  printf ' %s' "${found[@]}" >&2
  printf '.\nRemove it with `git rm --cached`; keys live outside the repo (docs/dev.md).\n' >&2
  exit 1
fi
