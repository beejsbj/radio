"""Builds the wake-phrase model in src/main/assets/wake from the one sherpa-onnx publishes.

The model is k2-fsa's KWS Zipformer trained on GigaSpeech, `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01`
(Apache-2.0), from https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models. Radio runs it with
audio.soniqo.speech.KeywordSpotter, which wants its own file layout. This renames the graph's inputs and outputs and
writes config.json from the model's metadata; no weight changes. The int8 files are used: on ten computer voices they
heard as much as the full ones at a third of the size.

pieces.txt holds the vocabulary with each piece's score, in token order, so the phone can spell new names itself.

    uv run --with onnx --with sentencepiece python -I build_model.py SHERPA_MODEL_DIR OUT_DIR
"""

import json
import re
import sys
from pathlib import Path

import onnx
import sentencepiece as spm

STEM = "epoch-12-avg-2-chunk-16-left-64"
CHUNK = 16  # encoder frames


def rename(model, mapping):
    graph = model.graph
    for node in graph.node:
        node.input[:] = [mapping.get(n, n) for n in node.input]
        node.output[:] = [mapping.get(n, n) for n in node.output]
    for value in [*graph.input, *graph.output]:
        value.name = mapping.get(value.name, value.name)
        for dim in value.type.tensor_type.shape.dim:
            if dim.dim_param == "N":  # one stream at a time: the spotter wants the shapes fixed
                dim.ClearField("dim_param")
                dim.dim_value = 1
    # The quantizer left its own guesses at the shapes inside. With the batch fixed, ONNX Runtime trusts a wrong one and
    # every call to the encoder fails.
    del graph.value_info[:]


def state_name(name):
    if name == "embed_states":
        return "cached_embed_left_pad"
    kind, layer = re.fullmatch(r"cached_(key|nonlin_attn|val1|val2|conv1|conv2)_(\d+)", name).groups()
    return f"cache_s{layer}_l0_{kind}"


def dims(value):
    return [d.dim_value for d in value.type.tensor_type.shape.dim]


def main(src, out):
    src, out = Path(src), Path(out)
    out.mkdir(parents=True, exist_ok=True)

    encoder = onnx.load(src / f"encoder-{STEM}.int8.onnx")
    meta = {p.key: p.value for p in encoder.metadata_props}
    assert meta["model_type"] == "zipformer2" and int(meta["T"]) == CHUNK * 2 + 13, meta
    inputs = [i.name for i in encoder.graph.input]
    assert inputs[0] == "x" and inputs[-2:] == ["embed_states", "processed_lens"], inputs
    states = [state_name(s) for s in inputs[1:-2]]
    mapping = {s: state_name(s) for s in inputs[1:-1]}
    rename(encoder, mapping | {f"new_{old}": f"new_{new}" for old, new in mapping.items()})
    onnx.save(encoder, out / "encoder.onnx")
    shapes = {i.name: dims(i) for i in encoder.graph.input}
    joiner_dim = dims(encoder.graph.output[0])[-1]

    # The int8 decoder saves little and its embedding is what the search leans on most, so this one is full size.
    decoder = onnx.load(src / f"decoder-{STEM}.onnx")
    decoder_meta = {p.key: p.value for p in decoder.metadata_props}
    rename(decoder, {})
    onnx.save(decoder, out / "decoder.onnx")

    joiner = onnx.load(src / f"joiner-{STEM}.int8.onnx")
    rename(joiner, {"logit": "logits"})
    onnx.save(joiner, out / "joiner.onnx")

    vocab = int(decoder_meta["vocab_size"])
    config = {
        "runtime": "soniqo-kws-onnx-v1",
        "modelName": "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01",
        "license": "Apache-2.0",
        "language": "en",
        "feature": {
            "type": "kaldi-fbank", "sampleRate": 16000, "numMelBins": 80, "frameLengthMs": 25, "frameShiftMs": 10,
            "dither": 0, "snipEdges": False, "normalizeSamples": True, "highFreq": -400,
        },
        "encoder": {
            "chunkSize": CHUNK, "totalInputFrames": CHUNK * 2 + 13, "outputFrames": CHUNK // 2, "joinerDim": joiner_dim,
            "layerStateNames": states, "layerStateShapes": [shapes[s] for s in states],
            "cachedEmbedLeftPadShape": shapes["cached_embed_left_pad"],
        },
        "decoder": {
            "vocabSize": vocab, "blankId": 0, "contextSize": int(decoder_meta["context_size"]), "decoderDim": joiner_dim,
        },
        "kws": {"defaultNumTrailingBlanks": 1, "autoResetSeconds": 1.5},
    }
    (out / "config.json").write_text(json.dumps(config, indent=2) + "\n")

    pieces = spm.SentencePieceProcessor(model_file=str(src / "bpe.model"))
    assert pieces.get_piece_size() == vocab
    lines = [f"{pieces.id_to_piece(i)}\t{pieces.get_score(i):.5f}" for i in range(vocab)]
    (out / "pieces.txt").write_text("\n".join(lines) + "\n")


if __name__ == "__main__":
    main(*sys.argv[1:3])
