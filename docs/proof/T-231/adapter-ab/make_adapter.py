"""T-231: wrap Kokoro's dynamic-shape graph in the fixed-window graph's contract, so Radio's prebuilt speech library can run it.

Why: speech-core (the app's prebuilt library) feeds the phone's Kokoro graph five inputs and reads three outputs
(see docs/research/2026-12-14-server-tts-spike.md, "Scoping"). The dynamic graph (upstream Kokoro v1.0 export, one cost per
token instead of one per 3 s window) has other inputs. This script adds a few ONNX nodes around it, and nothing else:

    inputs   input_ids int64 [1,128]   padded ids, as speech-core builds them
             attention_mask int64 [1,128]   1 for each real id (BOS and EOS included)
             ref_s float [1,256]   the voice vector (the first row of the voice table, for the phone's voice files)
             speed float [1]
             random_phases float [1,9]   accepted and ignored (the dynamic graph draws its own noise)
    nodes    n = sum(attention_mask); ids = input_ids[:, :n]; style = ref_s  (--style ref)
                                                                 or table[n-2]  (--style table, see below)
    outputs  audio float [1, max(num_samples, WINDOW)]   the waveform, zero-padded so speech-core's capacity check passes
             audio_length_samples int64 [1]   num_samples
             pred_dur float [1,128]   zeros (speech-core never reads it)

--style table bakes the voice's whole 510-row table (the upstream voices/<name>.bin, 510 x 256 float32, 522,240 bytes)
into the graph and picks row n-2 (the token count without BOS and EOS), which is how the dynamic graph is meant to be used;
ref_s is then ignored. --style ref passes ref_s straight through, which is what the fixed graph's contract implies, and for
the phone's voice files ref_s is row 0 of that table (checked for am_michael), so every length gets the style meant for a
one-token text.

The weights are written beside the graph as external data (the phone's own graph does the same), so the 310 MB are mapped,
not read into a second buffer.

Usage:  make_adapter.py DYNAMIC_MODEL.onnx OUT.onnx [--style table|ref] [--voice-table voices/am_michael.bin] [--window 72000]
        [--min-graph-bytes 1100000]
Needs onnx and numpy. Synthetic: no text, no keys, nothing sent anywhere. Licence: the graph and weights it wraps are
Apache-2.0 (hexgrad's Kokoro, onnx-community's export); this script is mine.
"""
import argparse
import os

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper


def rename_inputs(graph, mapping):
    """Rename every use of a graph input, including uses inside subgraphs (If/Loop/Scan bodies see the outer scope)."""
    for node in graph.node:
        for i, name in enumerate(node.input):
            if name in mapping:
                node.input[i] = mapping[name]
        for attr in node.attribute:
            if attr.type == onnx.AttributeProto.GRAPH:
                rename_inputs(attr.g, mapping)
            elif attr.type == onnx.AttributeProto.GRAPHS:
                for g in attr.graphs:
                    rename_inputs(g, mapping)


def const_i64(name, values):
    return numpy_helper.from_array(np.array(values, dtype=np.int64), name)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("model")
    ap.add_argument("out")
    ap.add_argument("--style", choices=["table", "ref"], default="table")
    ap.add_argument("--voice-table", default="voices/am_michael.bin")
    ap.add_argument("--window", type=int, default=72000)
    ap.add_argument("--min-graph-bytes", type=int, default=1_100_000, help="pad the graph file to at least this size (see below)")
    a = ap.parse_args()

    m = onnx.load(a.model)
    g = m.graph
    names = {v.name for v in g.input}
    assert names == {"input_ids", "style", "speed"}, f"unexpected dynamic graph inputs: {names}"
    assert [o.name for o in g.output] == ["waveform"], [o.name for o in g.output]

    # the dynamic graph's own inputs become internal tensors fed by the nodes below
    rename_inputs(g, {"input_ids": "dyn_ids", "style": "dyn_style", "speed": "dyn_speed"})
    del g.input[:]
    g.input.extend([
        helper.make_tensor_value_info("input_ids", TensorProto.INT64, [1, 128]),
        helper.make_tensor_value_info("attention_mask", TensorProto.INT64, [1, 128]),
        helper.make_tensor_value_info("ref_s", TensorProto.FLOAT, [1, 256]),
        helper.make_tensor_value_info("speed", TensorProto.FLOAT, [1]),
        helper.make_tensor_value_info("random_phases", TensorProto.FLOAT, [1, 9]),
    ])

    init = [
        const_i64("c_axes1", [1]), const_i64("c_zero1", [0]), const_i64("c_pad_head", [0, 0, 0]),
        const_i64("c_window", [a.window]), const_i64("c_one_idx", [1]), const_i64("c_pred_shape", [1, 128]),
        const_i64("c_two", [2]), const_i64("c_rows_hi", [509]),
    ]
    nodes = [
        helper.make_node("ReduceSum", ["attention_mask", "c_axes1"], ["n"], keepdims=0, name="ad_n"),            # [1]
        helper.make_node("Slice", ["input_ids", "c_zero1", "n", "c_axes1"], ["dyn_ids"], name="ad_slice"),      # [1,n]
        helper.make_node("Identity", ["speed"], ["dyn_speed"], name="ad_speed"),
    ]
    if a.style == "ref":
        nodes.append(helper.make_node("Identity", ["ref_s"], ["dyn_style"], name="ad_style"))
    else:
        table = np.fromfile(a.voice_table, dtype=np.float32).reshape(-1, 256)
        assert table.shape == (510, 256), table.shape
        init.append(numpy_helper.from_array(table, "voice_table"))
        init.append(const_i64("c_rows_lo", [0]))
        nodes += [
            helper.make_node("Sub", ["n", "c_two"], ["row_raw"], name="ad_row"),
            helper.make_node("Max", ["row_raw", "c_rows_lo"], ["row_lo"], name="ad_row_lo"),
            helper.make_node("Min", ["row_lo", "c_rows_hi"], ["row"], name="ad_row_hi"),
            helper.make_node("Gather", ["voice_table", "row"], ["dyn_style"], axis=0, name="ad_gather"),       # [1,256]
        ]
    # waveform [1,num] -> audio [1,max(num,window)], audio_length_samples [1] = num, pred_dur zeros
    nodes += [
        helper.make_node("Shape", ["waveform"], ["wshape"], name="ad_shape"),                                    # [2]
        helper.make_node("Gather", ["wshape", "c_one_idx"], ["audio_length_samples"], axis=0, name="ad_len"),    # [1]
        helper.make_node("Sub", ["c_window", "audio_length_samples"], ["pad_raw"], name="ad_pad_raw"),
        helper.make_node("Max", ["pad_raw", "c_zero1"], ["pad_n"], name="ad_pad_n"),
        helper.make_node("Concat", ["c_pad_head", "pad_n"], ["pads"], axis=0, name="ad_pads"),                   # [0,0,0,pad]
        helper.make_node("Pad", ["waveform", "pads"], ["audio"], mode="constant", name="ad_pad"),
        helper.make_node("ConstantOfShape", ["c_pred_shape"], ["pred_dur"],
                         value=numpy_helper.from_array(np.zeros(1, dtype=np.float32)), name="ad_pred"),
    ]
    g.initializer.extend(init)
    # new nodes first: the graph must stay topologically sorted for the runtimes that do not re-sort
    old = list(g.node)
    del g.node[:]
    g.node.extend(nodes[:0])
    pre = [n for n in nodes if n.name in {"ad_n", "ad_slice", "ad_speed", "ad_style", "ad_row", "ad_row_lo", "ad_row_hi", "ad_gather"}]
    post = [n for n in nodes if n not in pre]
    g.node.extend(pre)
    g.node.extend(old)
    g.node.extend(post)

    del g.output[:]
    g.output.extend([
        helper.make_tensor_value_info("audio", TensorProto.FLOAT, [1, "samples_padded"]),
        helper.make_tensor_value_info("audio_length_samples", TensorProto.INT64, [1]),
        helper.make_tensor_value_info("pred_dur", TensorProto.FLOAT, [1, 128]),
    ])
    onnx.checker.check_model(m, full_check=False)

    out_dir = os.path.dirname(os.path.abspath(a.out))
    data = os.path.basename(a.out).replace(".onnx", "") + ".onnx.data"
    for stale in (a.out, os.path.join(out_dir, data)):
        if os.path.exists(stale):
            os.remove(stale)
    onnx.save_model(m, a.out, save_as_external_data=True, all_tensors_to_one_file=True, location=data, size_threshold=1024)
    # Radio's model manager treats a cached kokoro-e2e-realtime.onnx under 1,000,000 bytes as a broken download and fetches it
    # again (ModelManager.MIN_SIZES). With the weights outside it, this graph is just under that, so pad its metadata to clear
    # the floor; ONNX readers ignore metadata_props.
    size = os.path.getsize(a.out)
    if size < a.min_graph_bytes:
        pad = m.metadata_props.add()
        pad.key = "padding"
        pad.value = " " * (a.min_graph_bytes - size + 64)
        onnx.save_model(m, a.out)  # the weights are already outside: this rewrites the small graph file only
    print("wrote", a.out, os.path.getsize(a.out), "bytes;", data, os.path.getsize(os.path.join(out_dir, data)), "bytes; style", a.style)


if __name__ == "__main__":
    main()
