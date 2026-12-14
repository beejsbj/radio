"""T-231: check the wrapped dynamic graph (make_adapter.py) on bjslab, with synthetic text only.

  adapter_check.py parity            does the adapter give the dynamic graph's audio? and the phone's graph's lengths?
  adapter_check.py time GRAPH THREADS REPEATS     render time per chunk (GRAPH: fixed | table | ref)

Run from a folder that holds: kokoro-e2e-realtime.onnx + kokoro-e2e.onnx.data + vocab_index.json + us_gold.json + us_silver.json +
voices/am_michael.bin (soniqo/Kokoro-82M-ONNX at the app's pinned revision b561586381f1b212a8d6bd2a46483e04f54f4ebf), the dynamic
graph as dyn/model.onnx and its table as dyn/voices/am_michael.bin (onnx-community/Kokoro-82M-v1.0-ONNX at revision
1939ad2a8e416c0acfeecc08a694d14ef25f2231), and adapter_table.onnx / adapter_ref.onnx (+ .data) from make_adapter.py. It imports
the chunker from ../server-tts/sdk_bench.py (which follows soniqo/speech-core's chunking; see its header), so keep this folder's
sibling layout, and needs onnxruntime and numpy on Linux. The text is the ten made-up sentences in sdk_bench.py; audio is thrown away.
"""
import json
import os
import resource
import statistics
import sys
import time

import numpy as np
import onnxruntime as ort

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "server-tts"))
import sdk_bench as sb  # noqa: E402  (reads vocab_index.json, us_gold.json, us_silver.json from the current folder)

P = sb.PROFILE["realtime"]
WINDOW = P["window"]
VOICE_ROW0 = np.fromfile("voices/am_michael.bin", dtype=np.float32).reshape(1, 256)
TABLE = np.fromfile("dyn/voices/am_michael.bin", dtype=np.float32).reshape(510, 256)
GRAPHS = {"fixed": "kokoro-e2e-realtime.onnx", "table": "adapter_table.onnx", "ref": "adapter_ref.onnx"}


def chunks():
    """[(reply, sentence_no, chunk_text, ids)] chunked as speech-core does (28-token budget, 33 hard)."""
    out = []
    for reply, nums in sb.REPLIES.items():
        for k in nums:
            for text in sb.chunk(sb.SENTENCES[k - 1], P["budget"], P["hard"]):
                ids = [0] + [sb.vocab[c] for c in sb.phonemize(text) if c in sb.vocab] + [0]
                out.append((reply, k, text, ids))
    return out


def session(path, threads):
    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    return ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])


def padded(ids):
    x = np.zeros((1, 128), np.int64)
    x[0, :len(ids)] = ids
    m = np.zeros((1, 128), np.int64)
    m[0, :len(ids)] = 1
    return x, m


def run_contract(sess, ids, seed=1):
    x, m = padded(ids)
    phases = np.random.default_rng(seed).random((1, 9), dtype=np.float32)
    return sess.run(None, {"input_ids": x, "attention_mask": m, "ref_s": VOICE_ROW0,
                           "speed": np.ones(1, np.float32), "random_phases": phases})


def run_dyn(sess, ids, style):
    return sess.run(None, {"input_ids": np.array([ids], np.int64), "style": style, "speed": np.ones(1, np.float32)})[0][0]


def parity():
    cs = chunks()
    res = {}
    # one session at a time: the dynamic graph, an adapter and the phone's graph together would not fit in the job's 2 GiB
    s = session("dyn/model.onnx", 3)
    res["dyn_table_a"] = [run_dyn(s, c[3], TABLE[len(c[3]) - 2][None]) for c in cs]
    res["dyn_table_b"] = [run_dyn(s, c[3], TABLE[len(c[3]) - 2][None]) for c in cs]
    res["dyn_ref_a"] = [run_dyn(s, c[3], VOICE_ROW0) for c in cs]
    res["dyn_ref_b"] = [run_dyn(s, c[3], VOICE_ROW0) for c in cs]
    del s
    outs = {}
    for name in ("table", "ref"):
        s = session(GRAPHS[name], 3)
        outs[name] = [run_contract(s, c[3]) for c in cs]
        del s
    s = session(GRAPHS["fixed"], 3)
    fixed = [run_contract(s, c[3]) for c in cs]
    del s

    def cmp(a, b):
        n = min(len(a), len(b))
        d = np.abs(a[:n] - b[:n])
        return dict(len_a=len(a), len_b=len(b), max_abs=float(d.max()), rel_rms=float(np.sqrt((d ** 2).sum() / max((b[:n] ** 2).sum(), 1e-12))))

    rows = []
    for i, c in enumerate(cs):
        row = dict(reply=c[0], sentence=c[1], tokens=len(c[3]) - 2)
        for name, ref_key, floor_key in (("table", "dyn_table_a", "dyn_table_b"), ("ref", "dyn_ref_a", "dyn_ref_b")):
            audio, length, pred = outs[name][i]
            n = int(length[0])
            valid = audio.reshape(-1)[:n]
            row[name] = cmp(valid, res[ref_key][i])
            row[name]["noise_floor"] = cmp(res[floor_key][i], res[ref_key][i])
            row[name]["pad_all_zero"] = bool(not audio.reshape(-1)[n:].any())
            row[name]["capacity"] = int(audio.size)
            row[name]["len_vs_phone_graph"] = n / int(fixed[i][1][0])
            row[name]["dtypes"] = [str(audio.dtype), str(length.dtype), str(pred.dtype)]
            row[name]["pred_shape"] = list(pred.shape)
        row["phone_graph_len"] = int(fixed[i][1][0])
        rows.append(row)
    print(json.dumps(rows))
    for name in ("table", "ref"):
        r = [x[name] for x in rows]
        print(f"[{name}] chunks={len(r)} lengths_equal={sum(x['len_a'] == x['len_b'] for x in r)}/{len(r)} "
              f"max_abs vs dynamic: worst {max(x['max_abs'] for x in r):.2e}, median {statistics.median(x['max_abs'] for x in r):.2e}; "
              f"dynamic vs itself (noise floor): worst {max(x['noise_floor']['max_abs'] for x in r):.2e}; "
              f"rel_rms worst {max(x['rel_rms'] for x in r):.2e}; pad zero {sum(x['pad_all_zero'] for x in r)}/{len(r)}; "
              f"capacity min {min(x['capacity'] for x in r)}; len/phone-graph median {statistics.median(x['len_vs_phone_graph'] for x in r):.3f} "
              f"(min {min(x['len_vs_phone_graph'] for x in r):.3f}, max {max(x['len_vs_phone_graph'] for x in r):.3f})")


def timing(graph, threads, repeats):
    cs = chunks()
    t0 = time.perf_counter()
    s = session(GRAPHS[graph], threads)
    load_s = time.perf_counter() - t0
    run_contract(s, cs[0][3])  # warm-up, discarded
    load0 = open("/proc/loadavg").read().split()[:3]
    per = []
    for c in cs:
        ts = []
        for r in range(repeats):
            t = time.perf_counter()
            out = run_contract(s, c[3], seed=r)
            ts.append(time.perf_counter() - t)
        n = int(out[1][0])
        per.append(dict(reply=c[0], sentence=c[1], tokens=len(c[3]) - 2, ms=1000 * statistics.median(ts), audio_s=n / sb.SR))
    replies = {}
    for p in per:
        replies.setdefault(p["reply"], []).append(p)
    rep = []
    for name, ps in replies.items():
        ready, play_end, stalls = 0.0, 0.0, 0
        for j, p in enumerate(ps):
            ready += p["ms"] / 1000
            if j == 0:
                play_end = ready + p["audio_s"]
            else:
                if ready > play_end:
                    stalls += 1
                    play_end = ready + p["audio_s"]
                else:
                    play_end += p["audio_s"]
        rep.append(dict(reply=name, chunks=len(ps), first_audio_ms=ps[0]["ms"], render_ms=sum(p["ms"] for p in ps),
                        audio_s=sum(p["audio_s"] for p in ps), stalls=stalls))
    out = dict(graph=graph, threads=threads, repeats=repeats, load_s=round(load_s, 2), load_before=load0,
               load_after=open("/proc/loadavg").read().split()[:3], max_rss_mb=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024,
               chunks=per, replies=rep)
    print(json.dumps(out))
    ms = [p["ms"] for p in per]
    rtf = [p["ms"] / 1000 / p["audio_s"] for p in per]
    print(f"[{graph}] chunks={len(per)} per-chunk ms median {statistics.median(ms):.0f} (min {min(ms):.0f}, max {max(ms):.0f}); "
          f"RTF median {statistics.median(rtf):.2f} (worst {max(rtf):.2f}); first audio per reply median "
          f"{statistics.median(r['first_audio_ms'] for r in rep):.0f} ms; stalls per reply median {statistics.median(r['stalls'] for r in rep)} "
          f"(worst {max(r['stalls'] for r in rep)}); render per reply median {statistics.median(r['render_ms'] for r in rep) / 1000:.1f} s for "
          f"{statistics.median(r['audio_s'] for r in rep):.1f} s of audio; load {load_s:.1f} s; peak RSS {out['max_rss_mb']} MB; host load {load0} -> {out['load_after']}")


if __name__ == "__main__":
    if sys.argv[1] == "parity":
        parity()
    else:
        timing(sys.argv[2], int(sys.argv[3]), int(sys.argv[4]))
