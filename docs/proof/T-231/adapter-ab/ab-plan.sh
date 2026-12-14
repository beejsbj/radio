#!/usr/bin/env bash
# T-231: print the plan file for app/proof/locked-speech-probe.sh that runs the adapter A/B, ABAB.
# It only prints text. Nothing here touches a phone. Use it through ab-run.sh, which saves and checks the original,
# stages the files, runs the probe, and puts the original back whatever the probe's exit code (README, "Recipe").
#
#   ARM_SHA256=<sha256 of ARM.onnx> docs/proof/T-231/adapter-ab/ab-plan.sh [ARM_FILE_STEM] > plan.txt
#
# A is the graph the call loads now: files/models/kokoro-e2e-realtime.onnx, the phone's own (pinned hash below). B is ARM_FILE_STEM
# (default adapter_ref) copied over it, with its weights file beside it. `restart-call` ends the call (CallRuntime closes the
# voice, which frees the speech pipeline) and starts a new one, which loads whichever graph is there; no force-stop.
#
# Every step that changes the phone's graph is guarded by a hash check and ends with a marker the wrapper counts:
#   AB_SWAPPED_OK    the saved original matched the pin, the adapter was copied in, and its hash matched
#   AB_RESTORED_OK   the saved original matched the pin, was copied back, and the live file matched the pin
# A guard that fails stops the `&&` chain, so nothing is copied and the marker is missing; the wrapper then calls the run invalid.
# The probe ignores adb exit codes, so the markers (and the wrapper's own restore and check) are what fail closed.
#
# Plan lines are split on whitespace by the probe and joined again by adb, so they carry no double spaces and no glob characters.
set -euo pipefail
arm=${1:-adapter_ref}
pkg=${PKG:-dev.burooj.cockpitradio}
pin=${ORIG_SHA256:-313a2539eeb9983e2146a46494950132d64d8b63480bf64614c43137319933da}
armsha=${ARM_SHA256:?set ARM_SHA256 to the hash of $arm.onnx (ab-run.sh reads it from SHA256SUMS)}
dir=files/models
live=$dir/kokoro-e2e-realtime.onnx
orig=files/ab-orig/kokoro-e2e-realtime.onnx
stage=/data/local/tmp/t231-ab
replies=${REPLIES:-10}

hash_is() { printf 'test "$(sha256sum %s | cut -c1-64)" = %s' "$1" "$2"; }
swap="$(hash_is $orig "$pin") && cp $stage/$arm.onnx.data $dir/$arm.onnx.data && cp $stage/$arm.onnx $live && $(hash_is $live "$armsha") && echo AB_SWAPPED_OK"
restore="$(hash_is $orig "$pin") && cp $orig $live && rm -f $dir/$arm.onnx.data && $(hash_is $live "$pin") && echo AB_RESTORED_OK"
maps="grep -c $arm /proc/\$(pidof -s $pkg)/maps"

# The restore comes first: the probe reads `finally` lines as it meets them. (The wrapper restores again, because the probe
# skips these lines when it exits early; see the README.)
cat <<PLAN
# T-231 adapter A/B plan: ABAB, $replies replies a run, arm B = $arm
finally adb run-as $pkg sh -c '$restore'
# A: the call loads files/models/kokoro-e2e-realtime.onnx; it must be the pinned original
adb run-as $pkg sh -c '$(hash_is $live "$pin") && echo AB_ORIGINAL_LIVE_OK'
run A1 --ei replies $replies
adb run-as $pkg sh -c '$swap'
restart-call
run B1 --ei replies $replies
# a count above 0 says the adapter's weights file is mapped (the first process of the app, pidof -s); 0 is not proof it was not used (ORT may read it instead)
adb run-as $pkg sh -c '$maps'
adb run-as $pkg sh -c '$restore'
restart-call
run A2 --ei replies $replies
adb run-as $pkg sh -c '$swap'
restart-call
run B2 --ei replies $replies
adb run-as $pkg sh -c '$maps'
PLAN
