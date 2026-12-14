"""Build Radio's keyword-spotting bundle (T-213) from sherpa-onnx's GigaSpeech KWS model.

The model is k2-fsa's icefall KWS Zipformer trained on GigaSpeech, as sherpa-onnx publishes it
(`sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01`, Apache-2.0). Radio runs it with the
keyword spotter already in soniqo's speech SDK (`audio.soniqo.speech.KeywordSpotter`), which
reads one fixed layout: `encoder.onnx`, `decoder.onnx`, `joiner.onnx` and a `config.json`
describing them. This script turns sherpa-onnx's files into that layout without touching a
weight: it renames the graph inputs and outputs, pins the batch size to 1, and writes the
config from the model's own metadata. It also writes `keywords.json`, the token ids of
Radio's command phrases and wake phrases (wake-phrases.json) from the model's own BPE vocabulary.

Usage (needs `onnx` and `sentencepiece`):
    python -I build_bundle.py SHERPA_MODEL_DIR OUT_DIR
"""

import json
import re
import shutil
import sys
from pathlib import Path

import onnx
import sentencepiece as spm

STEM = "epoch-12-avg-2-chunk-16-left-64"
CHUNK = 16  # decode chunk of 16 encoder frames (32 feature frames + 13 of right context)

# Radio's command phrases (spec user story 17), and the Feel marker (story 66, T-214). The call's
# spotter listens for these.
PHRASES = ["SEND NOW", "HOLD ON", "RADIO THAT FELT OFF"]

# The wake phrases (spec user stories 1 to 3, T-220) are data, in wake-phrases.json beside this script:
# each bot answers to "hey <name>" unless it lists its own phrases. The wake listener's spotter hears
# these, with no call open; the call's spotter ignores them.
WAKE_FILE = Path(__file__).with_name("wake-phrases.json")


def wake_phrases(path=WAKE_FILE):
    """[(phrase, bot id, bot name)] from wake-phrases.json, lowercase, each phrase once."""
    seen, out = set(), []
    for bot in json.loads(Path(path).read_text())["bots"]:
        for phrase in bot.get("phrases") or [f"hey {bot['name']}"]:
            phrase = " ".join(phrase.lower().split())
            if phrase in seen:
                raise SystemExit(f"wake phrase {phrase!r} listed twice")
            seen.add(phrase)
            out.append((phrase, bot["id"], bot["name"]))
    return out


def pin_batch(value_info):
    for dim in value_info.type.tensor_type.shape.dim:
        if dim.dim_param == "N":
            dim.ClearField("dim_param")
            dim.dim_value = 1


def rename_graph(model, mapping):
    graph = model.graph
    for node in graph.node:
        for i, name in enumerate(node.input):
            if name in mapping:
                node.input[i] = mapping[name]
        for i, name in enumerate(node.output):
            if name in mapping:
                node.output[i] = mapping[name]
    for value in list(graph.input) + list(graph.output):
        if value.name in mapping:
            value.name = mapping[value.name]
        pin_batch(value)


def state_name(sherpa_name):
    # cached_key_3 -> cache_s3_l0_key; embed_states -> cached_embed_left_pad
    if sherpa_name == "embed_states":
        return "cached_embed_left_pad"
    m = re.fullmatch(r"cached_(key|nonlin_attn|val1|val2|conv1|conv2)_(\d+)", sherpa_name)
    if not m:
        raise SystemExit(f"unexpected encoder state {sherpa_name}")
    return f"cache_s{m.group(2)}_l0_{m.group(1)}"


def dims(value):
    return [d.dim_value if d.dim_value else -1 for d in value.type.tensor_type.shape.dim]


def main(src, out):
    src, out = Path(src), Path(out)
    out.mkdir(parents=True, exist_ok=True)

    encoder = onnx.load(src / f"encoder-{STEM}.onnx")
    meta = {p.key: p.value for p in encoder.metadata_props}
    if meta.get("model_type") != "zipformer2" or int(meta["decode_chunk_len"]) != CHUNK * 2 or int(meta["T"]) != CHUNK * 2 + 13:
        raise SystemExit(f"unexpected encoder metadata {meta}")
    inputs = [i.name for i in encoder.graph.input]
    if inputs[0] != "x" or inputs[-1] != "processed_lens" or inputs[-2] != "embed_states":
        raise SystemExit(f"unexpected encoder inputs {inputs}")
    states = inputs[1:-2]
    mapping = {s: state_name(s) for s in states}
    mapping["embed_states"] = "cached_embed_left_pad"
    for s in states + ["embed_states"]:
        mapping["new_" + s] = "new_" + mapping[s]
    rename_graph(encoder, mapping)
    onnx.save(encoder, out / "encoder.onnx")
    by_name = {i.name: i for i in encoder.graph.input}
    state_names = [mapping[s] for s in states]
    state_shapes = [dims(by_name[n]) for n in state_names]
    pad_shape = dims(by_name["cached_embed_left_pad"])
    joiner_dim = dims(encoder.graph.output[0])[-1]

    decoder = onnx.load(src / f"decoder-{STEM}.onnx")
    dmeta = {p.key: p.value for p in decoder.metadata_props}
    rename_graph(decoder, {})
    onnx.save(decoder, out / "decoder.onnx")

    joiner = onnx.load(src / f"joiner-{STEM}.onnx")
    rename_graph(joiner, {"logit": "logits"})
    onnx.save(joiner, out / "joiner.onnx")

    vocab = int(dmeta["vocab_size"])
    config = {
        "runtime": "soniqo-kws-onnx-v1",
        "modelName": "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01",
        "license": "Apache-2.0",
        "language": "en",
        "feature": {
            "type": "kaldi-fbank", "sampleRate": 16000, "numMelBins": 80, "frameLengthMs": 25,
            "frameShiftMs": 10, "dither": 0, "snipEdges": False, "normalizeSamples": True,
            "highFreq": -400,
        },
        "encoder": {
            "chunkSize": CHUNK, "totalInputFrames": CHUNK * 2 + 13, "outputFrames": CHUNK // 2,
            "joinerDim": joiner_dim, "layerStateNames": state_names, "layerStateShapes": state_shapes,
            "cachedEmbedLeftPadShape": pad_shape,
        },
        "decoder": {"vocabSize": vocab, "blankId": 0, "contextSize": int(dmeta["context_size"]), "decoderDim": joiner_dim},
        "kws": {"defaultNumTrailingBlanks": 1, "autoResetSeconds": 1.5},
    }
    (out / "config.json").write_text(json.dumps(config, indent=2) + "\n")

    sp = spm.SentencePieceProcessor(model_file=str(src / "bpe.model"))
    if sp.get_piece_size() != vocab:
        raise SystemExit(f"bpe has {sp.get_piece_size()} pieces, the decoder {vocab}")
    keywords = [{"kind": "command", "phrase": p.lower(), "pieces": sp.encode(p, out_type=str), "tokens": sp.encode(p)} for p in PHRASES]
    for phrase, bot_id, bot_name in wake_phrases():
        # The model's vocabulary is upper case, as the command phrases above are.
        keywords.append({"kind": "wake", "phrase": phrase, "bot": bot_id, "name": bot_name,
                         "pieces": sp.encode(phrase.upper(), out_type=str), "tokens": sp.encode(phrase.upper())})
    tokens = [tuple(k["tokens"]) for k in keywords]
    if len(set(tokens)) != len(tokens):
        raise SystemExit("two phrases have the same tokens; the spotter needs each token sequence once")
    (out / "keywords.json").write_text(json.dumps(keywords, indent=2) + "\n")
    for name in ("tokens.txt",):
        shutil.copy(src / name, out / name)
    print(json.dumps(keywords))


if __name__ == "__main__":
    main(*sys.argv[1:3])
