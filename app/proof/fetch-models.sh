#!/usr/bin/env bash
# Fetch the speech model set Radio's calls use (soniqo ModelManager.ensureModels defaults with the
# enhancer off: INT8, Parakeet-EOU, ONNX, Kokoro short-turn, multilingual pack) into a directory laid
# out exactly as the app's files/models, with the markers ensureModels writes, so the app treats it
# as complete and downloads nothing.
set -euo pipefail
out=${1:?out dir}
hf=https://huggingface.co/soniqo
kokoro_rev=b561586381f1b212a8d6bd2a46483e04f54f4ebf
mkdir -p "$out/voices"
get() { # repo revision path
  local dest="$out/$3"
  [ -s "$dest" ] && return 0
  curl -fsSL --retry 5 -C - -o "$dest.part" "$hf/$1/resolve/$2/$3" && mv "$dest.part" "$dest"
  echo "got $3 $(stat -c %s "$dest")"
}
get Silero-VAD-v5-ONNX main silero-vad.onnx
for f in parakeet-eou-encoder.onnx parakeet-eou-decoder.onnx parakeet-eou-joint.onnx vocab.json config.json; do
  get Parakeet-EOU-120M-ONNX-INT8 main $f
done
for f in kokoro-e2e.onnx kokoro-e2e-realtime.onnx kokoro-e2e.onnx.data vocab_index.json us_gold.json us_silver.json \
         dict_fr.json dict_es.json dict_it.json dict_pt.json dict_hi.json \
         voices/af_heart.bin voices/ff_siwis.bin voices/ef_dora.bin voices/if_sara.bin voices/pf_dora.bin \
         voices/hf_alpha.bin voices/jf_alpha.bin voices/zf_xiaobei.bin; do
  get Kokoro-82M-ONNX $kokoro_rev $f
done
# The markers ensureModels writes (ModelManager: MODEL_VERSION 6, modelSetKey, recordKokoroRevision).
printf '6' > "$out/version.txt"
printf 'v6|precision=INT8|stt=PARAKEET_EOU|backend=ONNX|tts=KOKORO' > "$out/model-set.txt"
printf 'INT8' > "$out/precision.txt"
printf '%s' "$kokoro_rev" > "$out/kokoro-revision.txt"
chmod -R a+rX "$out"
du -sb "$out"; find "$out" -type f -printf '%s %P\n' | sort -k2
