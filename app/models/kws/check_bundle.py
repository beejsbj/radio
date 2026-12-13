import json, sys, numpy as np, onnxruntime as ort
d = sys.argv[1]; c = json.load(open(d + "/config.json")); e = c["encoder"]
enc = ort.InferenceSession(d + "/encoder.onnx")
exp_in = [("x", [1, 45, 80])] + list(zip(e["layerStateNames"], e["layerStateShapes"])) + [("cached_embed_left_pad", e["cachedEmbedLeftPadShape"]), ("processed_lens", [1])]
got_in = [(i.name, i.shape) for i in enc.get_inputs()]
assert [n for n, _ in exp_in] == [n for n, _ in got_in], "input names/order"
assert all(list(a[1]) == list(b[1]) for a, b in zip(exp_in, got_in)), "input shapes"
exp_out = ["encoder_out"] + ["new_" + n for n in e["layerStateNames"]] + ["new_cached_embed_left_pad", "new_processed_lens"]
assert exp_out == [o.name for o in enc.get_outputs()], "output names"
feeds = {n: np.zeros(s, dtype=np.int64 if n == "processed_lens" else np.float32) for n, s in exp_in}
outs = enc.run(None, feeds)
assert list(outs[0].shape) == [1, 8, 320], outs[0].shape
for (n, s), o in zip(exp_in[1:], outs[1:]): assert list(o.shape) == list(s), (n, o.shape)
dec = ort.InferenceSession(d + "/decoder.onnx"); j = ort.InferenceSession(d + "/joiner.onnx")
assert [(i.name, i.shape) for i in dec.get_inputs()] == [("y", [1, 2])] and dec.get_outputs()[0].name == "decoder_out"
assert [i.name for i in j.get_inputs()] == ["encoder_out", "decoder_out"] and j.get_outputs()[0].name == "logits"
do = dec.run(None, {"y": np.zeros((1, 2), np.int64)})[0]
lo = j.run(None, {"encoder_out": outs[0][:, 0, :], "decoder_out": do})[0]
print("ok: encoder/decoder/joiner match the soniqo-kws-onnx-v1 layout; logits", lo.shape)
