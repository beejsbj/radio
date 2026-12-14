#!/usr/bin/env bash
# T-231: run the adapter A/B on the phone, with the original put back whatever happens. Run it on bjslab, under the phone lock,
# after 2 am, as the README says. This is the only supported way to run the plan.
#
#   flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock docs/proof/T-231/adapter-ab/ab-run.sh OUT_DIR
#   docs/proof/T-231/adapter-ab/ab-run.sh --restore        # after a killed run, or to check the phone is as found
#
# What it does, in order, stopping with a message the moment a check fails:
#   1. the adapter files match SHA256SUMS; the phone's graph (files/models/kokoro-e2e-realtime.onnx) is the pinned original;
#      no earlier run left files/ab-orig behind;
#   2. the original is copied to files/ab-orig and the copy is hashed against the pin; the adapter files are pushed to
#      /data/local/tmp/t231-ab and hashed there against SHA256SUMS;
#   3. the plan (ab-plan.sh) runs through app/proof/locked-speech-probe.sh;
#   4. whatever the probe's exit code, and on INT, TERM and HUP, the original is copied back, the adapter's weights file is removed,
#      and the live graph's hash is compared with the pin. A mismatch prints RESTORE FAILED and exits 9;
#   5. the probe's log must hold two AB_SWAPPED_OK and one AB_RESTORED_OK (else exit 8: an arm did not run as planned, the run is not an A/B).
# Only when the restore is verified are files/ab-orig and the staged files deleted.
#
# Environment (the defaults are right on bjslab): ARM (adapter_ref), ADAPTER_DIR, PKG, REPLIES, ANDROID_SERIAL.
# For tests only: ADB (a command), PROBE (a command), ORIG_SHA256 (the pin).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
arm=${ARM:-adapter_ref}
adapter_dir=${ADAPTER_DIR:-/home/admin/.cache/cockpit-radio/t231-adapter}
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

say() { printf 'ab-run: %s\n' "$*"; }
die() { say "$1"; exit "${2:-1}"; }
dev() { "${adb[@]}" shell "run-as $pkg sh -c '$1'"; }   # $1 holds no single quotes
hash_is() { printf 'test "$(sha256sum %s | cut -c1-64)" = %s' "$1" "$2"; }

restore_script="$(hash_is $orig "$pin") && cp $orig $live && rm -f $dir/$arm.onnx.data && $(hash_is $live "$pin") && echo AB_RESTORED_OK"

restore() {
  local out
  out=$(dev "$restore_script" 2>&1)
  if [[ $out == *AB_RESTORED_OK* ]]; then say "the original is back and its hash matches the pin"; return 0; fi
  say "RESTORE FAILED: $out"
  say "the phone may still hold the adapter. Last resort: delete files/models/kokoro-e2e-realtime.onnx on the phone (run-as $pkg rm), and the next call fetches the pinned original (it needs the network)."
  return 1
}

if [[ ${1:-} == --restore ]]; then
  restore || exit 9
  dev "rm -rf files/ab-orig" >/dev/null; "${adb[@]}" shell "rm -rf $stage" >/dev/null
  say "restored; saved copy and staged files removed"; exit 0
fi

out=${1:?usage: ab-run.sh OUT_DIR | --restore}
mkdir -p "$out"

# 1. checks
[[ -f $adapter_dir/SHA256SUMS ]] || die "no $adapter_dir/SHA256SUMS" 2
(cd "$adapter_dir" && sha256sum -c SHA256SUMS >/dev/null 2>&1) || die "the adapter files do not match SHA256SUMS" 2
armsha=$(awk -v f="$arm.onnx" '$2 == f {print $1}' "$adapter_dir/SHA256SUMS")
[[ -n $armsha ]] || die "$arm.onnx is not in SHA256SUMS" 2
dev "test -f files/ab-orig/kokoro-e2e-realtime.onnx && echo EXISTS" 2>/dev/null | grep -q EXISTS \
  && die "files/ab-orig exists: an earlier run did not finish. Run: ab-run.sh --restore" 3
dev "$(hash_is $live "$pin") && echo PIN_OK" 2>/dev/null | grep -q PIN_OK \
  || die "files/models/kokoro-e2e-realtime.onnx is not the pinned original (or is missing): refusing to touch the phone. If a run was killed, try: ab-run.sh --restore" 4

# 2. save the original and prove the copy; stage the adapter and prove it
saved=$(dev "mkdir -p files/ab-orig && cp $live $orig && $(hash_is $orig "$pin") && echo SAVED_OK" 2>&1)
[[ $saved == *SAVED_OK* ]] || { dev "rm -rf files/ab-orig" >/dev/null 2>&1; die "the saved copy of the original does not match the pin: $saved" 4; }
"${adb[@]}" shell "mkdir -p $stage" >/dev/null
for f in "$arm.onnx" "$arm.onnx.data"; do "${adb[@]}" push "$adapter_dir/$f" "$stage/$f" >/dev/null || die "could not push $f" 5; done
"${adb[@]}" shell "chmod 644 $stage/*" >/dev/null
for f in "$arm.onnx" "$arm.onnx.data"; do
  want=$(awk -v f="$f" '$2 == f {print $1}' "$adapter_dir/SHA256SUMS")
  got=$("${adb[@]}" shell "sha256sum $stage/$f" | cut -c1-64)
  [[ $got == "$want" ]] || { restore; die "staged $f has the wrong hash" 5; }
done

# 3. run, with the restore guaranteed
done_restore=0
final_restore() { (( done_restore )) || { done_restore=1; restore; }; }
trap 'final_restore; exit 130' INT TERM HUP
ARM_SHA256=$armsha ORIG_SHA256=$pin PKG=$pkg "$here/ab-plan.sh" "$arm" > "$out/plan.txt" || { restore; die "could not write the plan" 6; }
"$probe" - "$out/plan.txt" "$out" 2>&1 | tee "$out/ab-run.log"
probe_rc=${PIPESTATUS[0]}
say "the probe exited $probe_rc"

# 4. restore, checked
done_restore=1
if ! restore; then exit 9; fi
dev "rm -rf files/ab-orig" >/dev/null; "${adb[@]}" shell "rm -rf $stage" >/dev/null

# 5. did both arms run as planned?
swapped=$(grep -c AB_SWAPPED_OK "$out/ab-run.log"); restored=$(grep -c AB_RESTORED_OK "$out/ab-run.log")
if (( swapped != 2 || restored < 1 )); then
  say "an arm did not run as planned (AB_SWAPPED_OK $swapped of 2, AB_RESTORED_OK $restored of at least 1): this is not an A/B"; exit 8
fi
exit "$probe_rc"
