#!/usr/bin/env bash
# T-231: run the adapter A/B on the phone, with the original put back whatever happens. Run it on bjslab, under the phone lock,
# after 2 am, as the README says. This is the only supported way to run the plan.
#
#   flock -o -w 1800 $HOME/.cache/cockpit-radio/phone.lock docs/proof/T-231/adapter-ab/ab-run.sh OUT_DIR
#   docs/proof/T-231/adapter-ab/ab-run.sh --restore        # after a killed run; safe to run last, every time (see below)
#
# What it does, in order, stopping with a message the moment a check fails:
#   1. the adapter files match SHA256SUMS; then (T-347) Battery Saver is off, else exit 7, and the phone is charging with
#      its battery over 50% (MIN_BATTERY), else exit 10, touching nothing either way; then no earlier run left
#      files/ab-orig behind, and the phone's graph (files/models/kokoro-e2e-realtime.onnx) is the pinned original;
#   2. the original is copied to files/ab-orig and the copy is hashed against the pin; the adapter files are pushed to
#      /data/local/tmp/t231-ab and hashed there against SHA256SUMS;
#   3. the plan (ab-plan.sh) runs through app/proof/locked-speech-probe.sh;
#   4. whatever the probe's exit code, and on INT, TERM and HUP, the original is copied back, the adapter's weights file is removed,
#      and the live graph's hash is compared with the pin. A mismatch prints RESTORE FAILED and exits 9;
#   5. the probe's log must hold two AB_SWAPPED_OK lines and two AB_RESTORED_OK lines (the restore between B1 and A2, and the plan's `finally`), whole lines (else exit 8: an arm did not run as planned, the run is not an A/B).
# Only when the restore is verified are files/ab-orig and the staged files deleted.
# --restore: with a saved copy, it checks the copy against the pin, copies it back and checks the live graph; with no saved
# copy and the live graph at the pin, it says "the phone is as found" and exits 0, so it is safe as the closing step of every run
# (a killed run is the one path that skips the restore). With no saved copy and a live graph that is not the pin, it exits 9
# and says what is on the phone; it never advises deleting a model (README, "Manual restore").
#
# Environment (the defaults are right on bjslab): ARM (adapter_ref), ADAPTER_DIR, PKG, REPLIES, ANDROID_SERIAL.
# For tests only: ADB (a command), PROBE (a command), ORIG_SHA256 (the pin).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
arm=${ARM:-adapter_ref}
adapter_dir=${ADAPTER_DIR:-$HOME/.cache/cockpit-radio/t231-adapter}
pkg=${PKG:-dev.burooj.cockpitradio}
pin=${ORIG_SHA256:-313a2539eeb9983e2146a46494950132d64d8b63480bf64614c43137319933da}
probe=${PROBE:-$here/../../../../app/proof/locked-speech-probe.sh}
stage=/data/local/tmp/t231-ab
dir=files/models
live=$dir/kokoro-e2e-realtime.onnx
orig=files/ab-orig/kokoro-e2e-realtime.onnx
if [[ -n ${ADB:-} ]]; then
  adb=("$ADB")
else
  serial=${ANDROID_SERIAL:-$("$here/../../../../tools/local-config.sh" radio.adbSerial)}
  adb=(adb -s "$serial")
fi

# shellcheck source=app/proof/phone-checks.sh
source "$here/../../../../app/proof/phone-checks.sh"

say() { printf 'ab-run: %s\n' "$*"; }
die() { say "$1"; exit "${2:-1}"; }
dev() { "${adb[@]}" shell "run-as $pkg sh -c '$1'"; }   # $1 holds no single quotes
hash_is() { printf 'test "$(sha256sum %s | cut -c1-64)" = %s' "$1" "$2"; }

restore_script="$(hash_is $orig "$pin") && cp $orig $live && rm -f $dir/$arm.onnx.data && $(hash_is $live "$pin") && echo AB_RESTORED_OK"

# Put the original back, and say what is on the phone. 0: the phone holds the pinned original; 1: it may not.
restore() {
  local state out live_hash
  state=$(dev "test -e $orig && echo HAVE_ORIG || echo NO_ORIG" 2>/dev/null | tr -d '\r')
  case $state in
    HAVE_ORIG)
      out=$(dev "$restore_script" 2>&1 | tr -d '\r')
      if [[ $out == *AB_RESTORED_OK* ]]; then say "the original is back and its hash matches the pin"; return 0; fi
      say "RESTORE FAILED: $out"
      say "the saved copy is kept in files/ab-orig. The phone may still hold the adapter. See the README, 'Manual restore'."
      return 1 ;;
    NO_ORIG)
      live_hash=$(dev "sha256sum $live | cut -c1-64" 2>/dev/null | tr -d '\r')
      if [[ $live_hash == "$pin" ]]; then
        dev "rm -f $dir/$arm.onnx.data" >/dev/null 2>&1
        say "the phone is as found: no saved copy, and the live graph is the pinned original"; return 0
      fi
      if [[ -z $live_hash ]]; then
        say "RESTORE FAILED: could not read the live graph's hash (no answer from adb), and there is no saved copy. This command changed nothing. Re-run ab-run.sh --restore."
        return 1
      fi
      say "RESTORE FAILED: there is no saved copy (files/ab-orig) and the live graph hashes to $live_hash, not to the pin."
      say "the phone's graph is left as it is. See the README, 'Manual restore': fetch the pinned file, check its hash, and copy it in."
      return 1 ;;
    *)
      say "RESTORE FAILED: could not read the phone (no answer from adb). This command changed nothing, so whatever a run left on the phone is still there, possibly the adapter. Re-run ab-run.sh --restore."
      return 1 ;;
  esac
}

if [[ ${1:-} == --restore ]]; then
  restore || exit 9
  dev "rm -rf files/ab-orig" >/dev/null; "${adb[@]}" shell "rm -rf $stage" >/dev/null
  say "done; the saved copy and the staged files are removed"; exit 0
fi

out=${1:?usage: ab-run.sh OUT_DIR | --restore}
mkdir -p "$out"

# 1. checks
[[ -f $adapter_dir/SHA256SUMS ]] || die "no $adapter_dir/SHA256SUMS" 2
(cd "$adapter_dir" && sha256sum -c SHA256SUMS >/dev/null 2>&1) || die "the adapter files do not match SHA256SUMS" 2
armsha=$(awk -v f="$arm.onnx" '$2 == f {print $1}' "$adapter_dir/SHA256SUMS")
[[ -n $armsha ]] || die "$arm.onnx is not in SHA256SUMS" 2
# The README's precondition, checked rather than trusted (T-347): on the charger, battery over 50%.
check_battery_saver || die "Battery Saver must be off: the probe's timings would not be comparable" 7
check_charging || die "the phone must be charging with its battery over ${MIN_BATTERY:-50}%: plug it in and wait" 10
ab_state=$(dev "test -e $orig && echo EXISTS || echo ABSENT" 2>/dev/null | tr -d '\r')
case $ab_state in
  ABSENT) ;;
  EXISTS) die "files/ab-orig exists: an earlier run did not finish. Run: ab-run.sh --restore" 3 ;;
  *) die "could not tell whether files/ab-orig exists (no answer from adb): refusing to touch the phone" 3 ;;
esac
dev "$(hash_is $live "$pin") && echo PIN_OK" 2>/dev/null | grep -q PIN_OK \
  || die "files/models/kokoro-e2e-realtime.onnx is not the pinned original (or is missing): refusing to touch the phone. If a run was killed, try: ab-run.sh --restore" 4

# From here a signal restores first. (Before the save there is nothing to restore: the phone is as found.)
done_restore=0
final_restore() { (( done_restore )) || { done_restore=1; restore; }; }
trap 'final_restore; exit 130' INT TERM HUP

# 2. save the original (never over an existing copy) and prove the copy; stage the adapter and prove it
saved=$(dev "test ! -e $orig && mkdir -p files/ab-orig && cp $live $orig && $(hash_is $orig "$pin") && echo SAVED_OK" 2>&1 | tr -d '\r')
[[ $saved == *SAVED_OK* ]] || { dev "$(hash_is $orig "$pin") || rm -rf files/ab-orig" >/dev/null 2>&1; die "the saved copy of the original does not match the pin (or already existed): $saved" 4; }
"${adb[@]}" shell "mkdir -p $stage" >/dev/null
for f in "$arm.onnx" "$arm.onnx.data"; do "${adb[@]}" push "$adapter_dir/$f" "$stage/$f" >/dev/null || die "could not push $f" 5; done
"${adb[@]}" shell "chmod 644 $stage/*" >/dev/null
for f in "$arm.onnx" "$arm.onnx.data"; do
  want=$(awk -v f="$f" '$2 == f {print $1}' "$adapter_dir/SHA256SUMS")
  got=$("${adb[@]}" shell "sha256sum $stage/$f" | cut -c1-64)
  [[ $got == "$want" ]] || { restore; die "staged $f has the wrong hash" 5; }
done

# 3. run, with the restore guaranteed
ARM_SHA256=$armsha ORIG_SHA256=$pin PKG=$pkg "$here/ab-plan.sh" "$arm" > "$out/plan.txt" || { restore; die "could not write the plan" 6; }
"$probe" - "$out/plan.txt" "$out" 2>&1 | tee "$out/ab-run.log"
probe_rc=${PIPESTATUS[0]}
say "the probe exited $probe_rc"

# 4. restore, checked
done_restore=1
if ! restore; then exit 9; fi
dev "rm -rf files/ab-orig" >/dev/null; "${adb[@]}" shell "rm -rf $stage" >/dev/null

# 5. did both arms run as planned?
# Whole lines only: the probe also prints each plan command, and every swap and restore command contains its own marker text.
swapped=$(tr -d '\r' < "$out/ab-run.log" | grep -cx AB_SWAPPED_OK); restored=$(tr -d '\r' < "$out/ab-run.log" | grep -cx AB_RESTORED_OK)
if (( swapped != 2 || restored != 2 )); then
  say "an arm did not run as planned (AB_SWAPPED_OK $swapped of 2, AB_RESTORED_OK $restored of 2): this is not an A/B"; exit 8
fi
exit "$probe_rc"
