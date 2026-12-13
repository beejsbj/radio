#!/usr/bin/env bash
# Build Radio's keyword-spotting bundle (T-213) into OUT_DIR, from sherpa-onnx's pinned release.
#
#   app/models/kws/build-bundle.sh OUT_DIR
#
# Downloads sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01 (Apache-2.0, 17.6 MB) from
# k2-fsa/sherpa-onnx's `kws-models` release, checks its SHA-256, and runs build_bundle.py on it
# with uv. The bundle is about 14 MB: encoder.onnx, decoder.onnx, joiner.onnx, config.json,
# keywords.json and tokens.txt. Put it on the phone with app/proof/push-private-files.sh.
set -euo pipefail

out=${1:?usage: build-bundle.sh OUT_DIR}
here=$(cd "$(dirname "$0")" && pwd)
name=sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01
url=https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$name.tar.bz2
sha=f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
curl -fsSL -o "$work/model.tar.bz2" "$url"
echo "$sha  $work/model.tar.bz2" | sha256sum -c - 2>/dev/null || echo "$sha  $work/model.tar.bz2" | shasum -a 256 -c -
mkdir "$work/src"
tar -xjf "$work/model.tar.bz2" -C "$work/src"
uv run -q --with onnx --with sentencepiece python -I "$here/build_bundle.py" "$work/src/$name" "$out"
uv run -q --with onnxruntime --with numpy python -I "$here/check_bundle.py" "$out"
cp "$work/src/$name/README.md" "$out/SOURCE-README.md"
