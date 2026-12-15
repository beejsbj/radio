#!/usr/bin/env bash
# T-231: tests for ab-run.sh / ab-plan.sh's guards, on a fake phone (a folder) and a fake probe. No phone, no adb, no network.
#
#   docs/proof/T-231/adapter-ab/test-ab-guards.sh            # prints PASS or FAIL per case, exits 1 on any failure
#   AB_DIR=/some/copy docs/proof/T-231/adapter-ab/test-ab-guards.sh    # the same tests against another copy of the scripts
#
# The fake adb answers `push` and `shell` by running the command in a folder standing for the phone, `run-as` inside its app
# folder, with /data/local/tmp mapped to a folder beside it. The fake probe reads the plan the way locked-speech-probe.sh does
# (`adb` lines run as `adb shell $rest`, word-split and unquoted; `finally` lines run only after the loop; `restart-call` can be
# made to exit early, as the real probe does with exit 4) and records the live graph's hash at each `run`.
# Needs bash, sha256sum (or shasum), and awk.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
ab=${AB_DIR:-$here}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
fails=0

# a sha256sum for machines without one (macOS)
mkdir -p "$work/bin"
if ! command -v sha256sum >/dev/null; then printf '#!/bin/sh\nexec shasum -a 256 "$@"\n' > "$work/bin/sha256sum"; chmod +x "$work/bin/sha256sum"; fi
export PATH="$work/bin:$PATH"
sha() { sha256sum "$1" | cut -c1-64; }

# a cp that can corrupt what it writes: FAKE_CP_CORRUPT=swap (the adapter copied over the live graph) or restore (anything copied from ab-orig)
mkdir -p "$work/cpbin"
cat > "$work/cpbin/cp" <<'CP'
#!/bin/sh
/bin/cp "$@" || exit $?
for last; do :; done
case "${FAKE_CP_CORRUPT:-}:$1" in
  swap:*/adapter_ref.onnx|restore:*ab-orig*) echo corrupted >> "$last" ;;
esac
CP
chmod +x "$work/cpbin/cp"
cat > "$work/fake-adb" <<'ADB'
#!/usr/bin/env bash
root=$FAKE_ROOT; tmpd=$root/tmp
# FAKE_ADB_FAIL_NTH=n: the nth `shell` call fails with no output (a dropped adb call)
# The battery: FAKE_BATTERY_LEVEL (default 80), FAKE_POWERED (default AC; none for on battery), FAKE_BATTERY=gone (no
# answer); FAKE_LOW_POWER (default 0). Neither is counted among the shell calls FAKE_ADB_FAIL_NTH numbers.
if [[ "$*" == "shell settings get global low_power" ]]; then printf '%s\r\n' "${FAKE_LOW_POWER-0}"; exit 0; fi
if [[ "$*" == "shell dumpsys battery"* ]]; then
  [[ ${FAKE_BATTERY:-} == gone ]] && exit 1
  printf 'Current Battery Service state:\r\n  AC powered: %s\r\n  USB powered: false\r\n  status: 2\r\n  level: %s\r\n' \
    "$([[ ${FAKE_POWERED:-AC} == AC ]] && echo true || echo false)" "${FAKE_BATTERY_LEVEL:-80}"
  exit 0
fi
if [[ $1 == shell && -n ${FAKE_ADB_FAIL_NTH:-} ]]; then
  n=$(( $(cat "$root/adb-calls" 2>/dev/null || echo 0) + 1 )); echo $n > "$root/adb-calls"
  [[ $n == "$FAKE_ADB_FAIL_NTH" ]] && exit 1
fi
[[ -n ${FAKE_CP_CORRUPT:-} ]] && export PATH="$FAKE_CPBIN:$PATH"
case $1 in
  push) shift; dst=${2/\/data\/local\/tmp/$tmpd}; mkdir -p "$(dirname "$dst")"; /bin/cp "$1" "$dst" ;;
  shell) shift; cmd="$*"; cmd=${cmd//\/data\/local\/tmp/$tmpd}
         if [[ $cmd == run-as\ * ]]; then rest=${cmd#run-as }; rest=${rest#* }; (cd "$root/app" && eval "$rest")
         else (cd "$root" && eval "$cmd"); fi ;;
esac
ADB
cat > "$work/fake-probe" <<'PROBE'
#!/usr/bin/env bash
# fake locked-speech-probe.sh: PROBE - PLAN OUT_DIR
plan=$2; out=$3; undo=(); restarts=0; adbn=0
live=$FAKE_ROOT/app/files/models/kokoro-e2e-realtime.onnx
sha() { sha256sum "$1" | cut -c1-64; }
while read -r -u 3 kind rest; do
  [[ -z $kind || $kind == \#* ]] && continue
  case $kind in
    finally) undo+=("${rest#adb }") ;;
    # the real probe prints each plan command before running it (step "adb shell $rest"), and each undo
    adb) adbn=$((adbn + 1)); printf '\n== now  adb shell %s\n' "$rest"
         # FAKE_DROP_PLAN_ADB=n: the nth adb line of the plan is printed but its call is lost (the probe ignores adb's exit codes)
         [[ ${FAKE_DROP_PLAN_ADB:-} == "$adbn" ]] || "$ADB" shell $rest ;;
    restart-call) restarts=$((restarts + 1)); [[ ${FAKE_EXIT_AT_RESTART:-} == "$restarts" ]] && { echo "probe: a call is already running: stopping"; exit 4; } ;;
    run) tag=${rest%% *}
         [[ ${FAKE_RM_STAGE:-} == "$tag" ]] && rm -rf "$FAKE_ROOT/tmp/t231-ab"   # an app that cannot read the staged files
         echo "run $tag: live graph $(sha "$live")" >> "$FAKE_ROOT/live-at-run.txt"
         [[ ${FAKE_CORRUPT_ORIG_AT_RUN:-} == "$tag" ]] && echo junk >> "$FAKE_ROOT/app/files/ab-orig/kokoro-e2e-realtime.onnx" ;;
  esac
done 3< "$plan"
for u in "${undo[@]}"; do printf '\n== now  undo: adb shell %s\n' "$u"; "$ADB" shell $u; done
PROBE
chmod +x "$work/fake-adb" "$work/fake-probe"

# a fresh fake phone and adapter folder; sets $root, $adir, $pin, $adapter_sha
new_world() {
  root=$(mktemp -d "$work/phone.XXXXXX"); adir=$root/adapter
  mkdir -p "$root/app/files/models" "$adir" "$root/tmp"
  echo "THE-PHONES-OWN-GRAPH" > "$root/app/files/models/kokoro-e2e-realtime.onnx"
  echo "THE-ADAPTER-GRAPH" > "$adir/adapter_ref.onnx"; echo "THE-ADAPTER-WEIGHTS" > "$adir/adapter_ref.onnx.data"
  (cd "$adir" && sha256sum adapter_ref.onnx adapter_ref.onnx.data > SHA256SUMS)
  pin=$(sha "$root/app/files/models/kokoro-e2e-realtime.onnx"); adapter_sha=$(sha "$adir/adapter_ref.onnx")
  ln -sfn "$root" "$work/current"
}
# run ab-run.sh against the current fake phone; extra args and FAKE_* variables pass through; output in $root/out.txt
run_ab() {
  FAKE_ROOT=$root FAKE_CPBIN=$work/cpbin ADB=$work/fake-adb PROBE=$work/fake-probe ORIG_SHA256=${PIN_OVERRIDE:-$pin} ADAPTER_DIR=$adir PKG=fake.pkg \
    "$ab/ab-run.sh" "$@" > "$root/out.txt" 2>&1
  rc=$?
}
live_file=app/files/models/kokoro-e2e-realtime.onnx
check() { # check NAME CONDITION...
  local name=$1; shift
  if "$@"; then echo "PASS  $name"; else echo "FAIL  $name"; sed 's/^/        | /' "$root/out.txt" | tail -12; fails=$((fails + 1)); fi
}
live_is_original() { [[ $(sha "$root/$live_file") == "$pin" ]]; }
no_adapter_left() { [[ ! -e $root/app/files/models/adapter_ref.onnx.data && ! -e $root/app/files/ab-orig ]]; }
said() { grep -q -- "$1" "$root/out.txt"; }

# 1. a full run: A, B, A, B; the adapter is live during B and the original is live during A and afterwards
new_world; PIN_OVERRIDE=""; run_ab "$root/out"
check "full run exits 0" test $rc -eq 0
check "full run: the original is back, nothing left behind" bash -c "$(declare -f sha live_is_original no_adapter_left); root=$root; live_file=$live_file; pin=$pin; PATH=$PATH; live_is_original && no_adapter_left"
check "full run: original live at A1 and A2, adapter live at B1 and B2" \
  bash -c "grep -c 'live graph $pin' $root/live-at-run.txt | grep -qx 2 && grep -c 'live graph $adapter_sha' $root/live-at-run.txt | grep -qx 2"

# 2. the phone's graph is not the pinned original: refuse, touch nothing
new_world; PIN_OVERRIDE=0000000000000000000000000000000000000000000000000000000000000000 run_ab "$root/out"; PIN_OVERRIDE=""
check "a phone graph that is not the pin is refused (exit 4)" test $rc -eq 4
check "refused: the graph untouched, no ab-orig, the probe never ran" bash -c "[[ \$(cat $root/$live_file) == THE-PHONES-OWN-GRAPH ]] && [[ ! -e $root/app/files/ab-orig ]] && [[ ! -e $root/live-at-run.txt ]]"

# 3. the probe exits early (as locked-speech-probe.sh does with exit 4): its `finally` never runs, the wrapper restores anyway
new_world; FAKE_EXIT_AT_RESTART=1 run_ab "$root/out"
check "an early probe exit: the run is called invalid (exit 8)" test $rc -eq 8
check "an early probe exit: the original is back and nothing is left behind" bash -c "$(declare -f sha live_is_original no_adapter_left); root=$root; live_file=$live_file; pin=$pin; PATH=$PATH; live_is_original && no_adapter_left"

# 4. the saved original is damaged mid-run: no swap into B2, and a restore that cannot be verified says so (exit 9)
new_world; FAKE_CORRUPT_ORIG_AT_RUN=B1 run_ab "$root/out"
check "a damaged saved original: RESTORE FAILED, exit 9" bash -c "[[ $rc -eq 9 ]] && grep -q 'RESTORE FAILED' $root/out.txt"
check "a damaged saved original: the second swap refused itself (one AB_SWAPPED_OK line, not two)" bash -c "[[ \$(tr -d '\\r' < $root/out/ab-run.log | grep -cx AB_SWAPPED_OK) -eq 1 ]]"
check "a damaged saved original is kept, not deleted" test -e "$root/app/files/ab-orig/kokoro-e2e-realtime.onnx"

# 5. a killed run left the adapter live and ab-orig behind; running again must not copy the adapter over the original
new_world
mkdir -p "$root/app/files/ab-orig"; cp "$root/$live_file" "$root/app/files/ab-orig/"          # the real original, saved by the killed run
cp "$adir/adapter_ref.onnx" "$root/$live_file"; cp "$adir/adapter_ref.onnx.data" "$root/app/files/models/"
run_ab "$root/out"
check "a re-run after a killed run is refused (exit 3)" test $rc -eq 3
check "the saved original is still the original" bash -c "[[ \$(cat $root/app/files/ab-orig/kokoro-e2e-realtime.onnx) == THE-PHONES-OWN-GRAPH ]]"
run_ab --restore
check "--restore puts the original back and cleans up" bash -c "$(declare -f sha live_is_original no_adapter_left); root=$root; live_file=$live_file; pin=$pin; PATH=$PATH; [[ $rc -eq 0 ]] && live_is_original && no_adapter_left"

# 6. --restore with a damaged saved copy does not claim success
new_world; mkdir -p "$root/app/files/ab-orig"; echo junk > "$root/app/files/ab-orig/kokoro-e2e-realtime.onnx"
cp "$adir/adapter_ref.onnx" "$root/$live_file"
run_ab --restore
check "--restore with a damaged copy fails (exit 9) and leaves the graph as it was" bash -c "[[ $rc -eq 9 ]] && [[ \$(cat $root/$live_file) == THE-ADAPTER-GRAPH ]]"

# 7. the adapter files do not match their hashes: stop before the phone is touched
new_world; echo tampered >> "$adir/adapter_ref.onnx.data"; run_ab "$root/out"
check "tampered adapter files are refused (exit 2) before the phone is touched" bash -c "[[ $rc -eq 2 ]] && [[ ! -e $root/app/files/ab-orig ]]"

# 8. the marker count is whole lines: the real probe prints every plan command, and each swap command contains its own marker text.
#    Both swaps refused (the staged files unreadable) must not read as a good run (case 1 is the good run, with the same echoing probe)
new_world; FAKE_RM_STAGE=A1 run_ab "$root/out"
check "both swaps refused: exit 8, never 0" test $rc -eq 8
check "both swaps refused: the original was live at all four runs, and is live after" bash -c "[[ \$(grep -c 'live graph $pin' $root/live-at-run.txt) -eq 4 ]] && [[ \$(cat $root/$live_file) == THE-PHONES-OWN-GRAPH ]]"

# 9. --restore on a phone that is as found: exit 0, no alarm, and no advice to delete anything
new_world; run_ab --restore
check "--restore on an unchanged phone exits 0 and says it is as found" bash -c "[[ $rc -eq 0 ]] && grep -q 'as found' $root/out.txt"
check "--restore on an unchanged phone: the graph untouched" bash -c "[[ \$(cat $root/$live_file) == THE-PHONES-OWN-GRAPH ]]"
new_world; cp "$adir/adapter_ref.onnx" "$root/$live_file"; run_ab --restore       # no saved copy, and the live graph is not the pin
check "--restore with no saved copy and a foreign graph exits 9, says what is there, leaves it alone" \
  bash -c "[[ $rc -eq 9 ]] && grep -q 'RESTORE FAILED' $root/out.txt && [[ \$(cat $root/$live_file) == THE-ADAPTER-GRAPH ]]"
check "no message advises deleting a model" bash -c "! grep -qi 'delete' $root/out.txt"

# 10. the phone-side hash check after a copy: a cp that writes wrong bytes must be caught
new_world; FAKE_CP_CORRUPT=restore run_ab "$root/out"
check "a restore whose copy comes out wrong is reported (RESTORE FAILED, exit 9)" bash -c "[[ $rc -eq 9 ]] && grep -q 'RESTORE FAILED' $root/out.txt"
new_world; FAKE_CP_CORRUPT=swap run_ab "$root/out"
check "a swap whose copy comes out wrong gives no AB_SWAPPED_OK (exit 8), and the original is put back" \
  bash -c "$(declare -f sha live_is_original no_adapter_left); root=$root; live_file=$live_file; pin=$pin; PATH=$PATH; [[ $rc -eq 8 ]] && [[ \$(tr -d '\r' < $root/out/ab-run.log | grep -cx AB_SWAPPED_OK) -eq 0 ]] && live_is_original && no_adapter_left"

# 11. a killed run's state (the original saved, the adapter live) and a dropped adb call on the first check: the saved original must survive
new_world
mkdir -p "$root/app/files/ab-orig"; cp "$root/$live_file" "$root/app/files/ab-orig/"
cp "$adir/adapter_ref.onnx" "$root/$live_file"; cp "$adir/adapter_ref.onnx.data" "$root/app/files/models/"
FAKE_ADB_FAIL_NTH=1 run_ab "$root/out"
check "a dropped adb call on the saved-original check refuses (exit 3) and leaves everything" \
  bash -c "[[ $rc -eq 3 ]] && [[ \$(cat $root/app/files/ab-orig/kokoro-e2e-realtime.onnx) == THE-PHONES-OWN-GRAPH ]] && [[ \$(cat $root/$live_file) == THE-ADAPTER-GRAPH ]]"

# 13. A, B, B, B: the restore between B1 and A2 is lost (the 4th adb line of the plan), so A2 would run on the adapter. The plan's `finally`
#     line still prints one AB_RESTORED_OK, so "at least one" is not enough: a valid run has exactly two
new_world; FAKE_DROP_PLAN_ADB=4 run_ab "$root/out"
check "a lost B1-to-A2 restore: not an A/B (exit 8), whatever the markers add up to" test $rc -eq 8
check "a lost B1-to-A2 restore: the original is back at the end" bash -c "$(declare -f sha live_is_original no_adapter_left); root=$root; live_file=$live_file; pin=$pin; PATH=$PATH; live_is_original && no_adapter_left"

# 14. the messages say what is on the phone, not 'nothing' or 'nothing was changed' when a run may have left the adapter live
new_world; cp "$adir/adapter_ref.onnx" "$root/$live_file"; FAKE_ADB_FAIL_NTH=1 run_ab --restore       # the first call (the saved-copy check) is dropped
check "--restore after a dropped call says to re-run it, and that a run may have left the adapter" \
  bash -c "[[ $rc -eq 9 ]] && grep -qi 're-run' $root/out.txt && grep -q 'adapter' $root/out.txt && ! grep -q 'nothing was changed' $root/out.txt"
new_world; cp "$adir/adapter_ref.onnx" "$root/$live_file"; FAKE_ADB_FAIL_NTH=2 run_ab --restore       # the second call (the live hash) is dropped
check "--restore with an unreadable live hash does not say it hashes to 'nothing'" \
  bash -c "[[ $rc -eq 9 ]] && ! grep -q \"'nothing'\" $root/out.txt && grep -q 'could not read' $root/out.txt && grep -qi 're-run' $root/out.txt"

# 13. (T-347) the README's charging precondition is checked: off the charger, at 50% or under, or unreadable, the run
# stops with exit 10 and touches nothing.
untouched() { bash -c "[[ \$(cat $root/$live_file) == THE-PHONES-OWN-GRAPH ]] && [[ ! -e $root/app/files/ab-orig ]] && [[ ! -e $root/live-at-run.txt ]] && [[ ! -e $root/tmp/t231-ab ]]"; }
new_world; FAKE_POWERED=none run_ab "$root/out"
check "not charging: refused (exit 10)" test $rc -eq 10
check "not charging: the phone untouched, the probe never ran" untouched
check "not charging: says so" said "not charging"
new_world; FAKE_BATTERY_LEVEL=50 run_ab "$root/out"
check "charging at 50%: refused (exit 10)" test $rc -eq 10
check "charging at 50%: the phone untouched" untouched
new_world; FAKE_BATTERY=gone run_ab "$root/out"
check "a battery that can't be read: refused (exit 10)" test $rc -eq 10
check "a battery that can't be read: the phone untouched" untouched
new_world; FAKE_BATTERY_LEVEL=51 run_ab "$root/out"
check "charging at 51%: runs (exit 0)" test $rc -eq 0
new_world; MIN_BATTERY=abc run_ab "$root/out"
check "a MIN_BATTERY that isn't a number: refused (exit 10), not waved through" test $rc -eq 10
check "a MIN_BATTERY that isn't a number: the phone untouched" untouched

# PR #50 round 1 (Sonnet 3): Battery Saver is checked here too, so the run says exit 7 and touches nothing, rather than
# saving the original and calling the run "not an A/B" (exit 8) when the probe stops inside it.
new_world; FAKE_LOW_POWER=1 run_ab "$root/out"
check "Battery Saver on: refused (exit 7)" test $rc -eq 7
check "Battery Saver on: the phone untouched, the probe never ran" untouched
check "Battery Saver on: says so" said "Battery Saver"

# 12. the plan reads one PID when the app has several
check "the maps check takes the first PID (pidof -s)" bash -c "ARM_SHA256=x $ab/ab-plan.sh | grep -c '/proc/.(pidof -s' | grep -qx 2"

(( fails == 0 )) && echo "all guards hold" || { echo "$fails failed"; exit 1; }
