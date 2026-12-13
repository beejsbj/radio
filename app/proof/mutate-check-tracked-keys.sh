#!/usr/bin/env bash
# Proves app/test-check-tracked-keys.sh bites: breaks app/check-tracked-keys.sh one way at a time (a mutant)
# and runs the same tests against each copy. Every mutant must turn the test red; the real script must stay green.
#   app/proof/mutate-check-tracked-keys.sh
set -uo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)" || { echo "can't make a temporary directory" >&2; exit 1; }
trap 'rm -rf "${work:?}"' EXIT
real="$here/check-tracked-keys.sh"
bad=0

STATUS=0
run() { # label, script: prints a line, leaves the test's exit status in STATUS
  local out
  out="$(CHECK_SCRIPT="$2" "$here/test-check-tracked-keys.sh" 2>&1)"; STATUS=$?
  printf '%-52s exit %s, %s failing checks' "$1" "$STATUS" "$(grep -c '^FAIL' <<<"$out")"
  local first; first="$(grep -m1 '^FAIL' <<<"$out" | cut -c1-90)"
  [ -n "$first" ] && printf '  (first: %s)' "$first"
  printf '\n'
}

mutant() { # label, python expression on `s` that returns the mutated text
  local label="$1" file="$work/mutant.sh"
  python3 - "$real" "$file" "$2" <<'PY'
import sys
src, dst, expr = sys.argv[1:4]
s = open(src).read()
t = eval(expr)
if t == s:
    sys.exit("mutation changed nothing: " + expr)
open(dst, "w").write(t)
PY
  chmod +x "$file"
  run "mutant: $label" "$file"
  [ "$STATUS" = 1 ] || { echo "  ^ SURVIVED: the test did not notice"; bad=$((bad + 1)); }
}

run "the real script" "$real"
[ "$STATUS" = 0 ] || { echo "  ^ the real script must pass"; bad=$((bad + 1)); }

# --- which files count ---
mutant "drop .pfx and .bks"            "s.replace('*.pfx|*.bks|', '')"
mutant "drop .keystore"                "s.replace('*.keystore|', '')"
mutant "drop .jks"                     "s.replace('*.jks|', '')"
mutant "drop .pkcs12 and .p12"         "s.replace('*.pkcs12|*.p12|', '')"
mutant "drop .jceks .pk12 .p8"         "s.replace('*.jceks|*.pk12|*.p8|', '')"
mutant "drop .pem"                     "s.replace('*.pem|', '')"
mutant "drop .key"                     "s.replace('*.key|', '')"
mutant "drop the signing/ folder rule" "s.replace('|signing/*|*/signing/*', '')"
mutant "case-sensitive match"          "s.replace(\"lower=\\\"\$(printf '%s' \\\"\$file\\\" | tr '[:upper:]' '[:lower:]')\\\"\", 'lower=\"\$file\"')"
mutant "keep trailing whitespace"      "s.replace('  lower=\"\${lower%\"\${lower##*[![:space:]]}\"}\"\n', '')"
# --- how names are read ---
mutant "read git ls-files without -z"  "s.replace('ls-files -z --recurse-submodules', 'ls-files --recurse-submodules | tr \"\\\\n\" \"\\\\0\"')"
mutant "skip submodules (no --recurse-submodules)" "s.replace(' --recurse-submodules', '')"
mutant "list from the folder, not the top of the checkout" "s.replace('git -C \"\$top\" ls-files', 'git -C \"\$here\" ls-files')"
# --- what counts as a checkout ---
mutant "A: .git test is -d (a link or file is not a checkout)" "s.replace('[ -e \"\$probe/.git\" ] || [ -L \"\$probe/.git\" ]', '[ -d \"\$probe/.git\" ]')"
mutant "A2: .git test misses a dangling link (-e only)"        "s.replace(' || [ -L \"\$probe/.git\" ]', '')"
mutant "B: no walk-up (only this folder is looked at)"         "s.replace('probe=\"\$(dirname \"\$probe\")\"', 'return 1')"
mutant "E: GIT_DIR is not a sign of a checkout"                "s.replace('[ -n \"\${GIT_DIR:-}\" ] && return 0\n', '')"
mutant "skip on 'not a repository' without the second opinion" "s.replace(' && ! looks_like_checkout; then exit 0', '; then exit 0')"
# --- failing closed ---
mutant "fail open (exit 0 when it can't look)" "s.replace('exit 2; }', 'exit 0; }')"
mutant "ignore a missing git binary"   "s.replace('looks_like_checkout && cannot \"git isn'\"'\"'t installed\"', ':')"
mutant "H: no LC_ALL=C (a translated git isn't recognised)" "s.replace('export LC_ALL=C', ':')"
mutant "I: temporary directory made before the checkout decision" "s.replace('# Decide first whether', 'work=\"\$(mktemp -d)\" || cannot \"can'\"'\"'t make a temporary directory\"\n# Decide first whether')"
mutant "no check on mktemp"            "s.replace(' || cannot \"can'\"'\"'t make a temporary directory (is TMPDIR usable?)\"', '')"

if [ "$bad" -eq 0 ]; then echo "all mutants caught"; else echo "$bad problem(s)"; exit 1; fi
