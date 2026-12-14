#!/usr/bin/env bash
# T-231: print the plan file for app/proof/locked-speech-probe.sh that runs the A/B of the wrapped dynamic graph, ABAB.
# It only prints text. Nothing here touches a phone; the device runner reads README.md first and runs the probe.
#
#   docs/proof/T-231/adapter-ab/ab-plan.sh [ARM_FILE_STEM]  > plan.txt
#
# A is whatever sits at files/models_tts/kokoro-e2e-realtime.onnx now (the phone's own graph; saved first, put back
# last, even if the run is cut short). B is ARM_FILE_STEM (default adapter_ref: voice-agnostic, see README) copied over it,
# with its weights file beside it. The probe's own `run` speaks the ten BenchmarkReplies at media volume 0; `restart-call`
# makes the next call load whichever graph is there.
# Needs staged files, from the runner: /data/local/tmp/t231-ab/ARM_FILE_STEM.onnx and ARM_FILE_STEM.onnx.data (README step 2).
set -euo pipefail
arm=${1:-adapter_ref}
pkg=dev.burooj.cockpitradio
dir=files/models_tts
orig=files/ab-orig
stage=/data/local/tmp/t231-ab
replies=${REPLIES:-10}

# The restore comes first in the plan: the probe reads `finally` lines as it meets them, so they must come before anything
# that can stop it. It puts the saved graph back, and removes the arm's weights file.
cat <<PLAN
# T-231 adapter A/B plan: ABAB, $replies replies a run, arm B = $arm
finally adb run-as $pkg sh -c 'cp $orig/kokoro-e2e-realtime.onnx $dir/kokoro-e2e-realtime.onnx; rm -f $dir/$arm.onnx.data'
# the graph the call loads first is the phone's own
adb run-as $pkg sh -c 'sha256sum $dir/kokoro-e2e-realtime.onnx $orig/kokoro-e2e-realtime.onnx'
run A1 --ei replies $replies
adb run-as $pkg sh -c 'cp $stage/$arm.onnx.data $dir/$arm.onnx.data; cp $stage/$arm.onnx $dir/kokoro-e2e-realtime.onnx; sha256sum $dir/kokoro-e2e-realtime.onnx'
adb am force-stop $pkg
restart-call
run B1 --ei replies $replies
adb run-as $pkg sh -c 'grep -c $arm /proc/\$(pidof $pkg)/maps'
adb run-as $pkg sh -c 'cp $orig/kokoro-e2e-realtime.onnx $dir/kokoro-e2e-realtime.onnx; sha256sum $dir/kokoro-e2e-realtime.onnx'
adb am force-stop $pkg
restart-call
run A2 --ei replies $replies
adb run-as $pkg sh -c 'cp $stage/$arm.onnx $dir/kokoro-e2e-realtime.onnx'
adb am force-stop $pkg
restart-call
run B2 --ei replies $replies
PLAN
