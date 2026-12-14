"""T-231 spike: Kokoro on bjslab's CPU, per sentence and per reply.

Usage:  tts_bench.py GRAPH THREADS REPEATS [--spin N]
  GRAPH    realtime | full   the phone's two fixed-window graphs (3 s and 5 s)
           dyn | dynint8     the upstream Kokoro v1.0 export of the same weights (dynamic shapes), FP32 or INT8
  THREADS  ONNX Runtime intra-op threads        REPEATS  runs of each sentence (a warm-up run is discarded)
  --spin N start N busy-loop processes first (not used for the numbers in the note: they would share the job's own CPU cap)

Run it in a folder holding (all fetched at the app's pinned revision b561586381f1b212a8d6bd2a46483e04f54f4ebf of
huggingface.co/soniqo/Kokoro-82M-ONNX unless noted): kokoro-e2e-realtime.onnx, kokoro-e2e.onnx, kokoro-e2e.onnx.data,
vocab_index.json, us_gold.json, us_silver.json, voices/am_michael.bin; for dyn/dynint8 also kokoro-v1.0.onnx,
kokoro-v1.0.int8.onnx and voices-v1.0.bin (github.com/thewh1teagle/kokoro-onnx, release model-files-v1.0); and a virtualenv
with onnxruntime and numpy.

NOTE on the fixed graphs: this script feeds each sentence (up to 126 phoneme tokens) to the graph as one call and splits
only when it overflows. speech-core, which the app uses, splits text to at most 28 tokens per call BEFORE the first call,
so the fixed-graph rows made with this script overstate the retries the phone pays. sdk_bench.py chunks the way speech-core
does; the note's phone-graph numbers come from it.

Output: one JSON line, a per-sentence table and a per-reply table (first audio, compute, real-time factor, stalls).
No message content; the sentences below are made up. Audio is thrown away.
"""
import json, os, re, statistics, subprocess, sys, time
import multiprocessing as mp
import numpy as np
import onnxruntime as ort

SENTENCES = [
    "Sure, I will check your calendar for tomorrow.",
    "Your next meeting starts at three o'clock this afternoon.",
    "I found two messages from Rose, and both of them are about dinner.",
    "Okay, the reminder is set for eight in the morning.",
    "The weather today is mostly cloudy with a high of about fifty degrees.",
    "I looked at the report you sent and the numbers in the second table do not add up.",
    "Let me know if you want me to move the call to Thursday instead, because Friday looks full.",
    "That sounds good, so I will send the draft to everyone on the team this evening and ask them for comments by the end of the week.",
    "Yes, I can do that.",
    "There are three things on your list today: pay the electric bill, call the dentist, and pick up the package from the front desk before the store closes.",
]
SR = 24000
MAX_TOKENS = 128

vocab = json.load(open("vocab_index.json"))["vocab"]
gold = json.load(open("us_gold.json"))
silver = json.load(open("us_silver.json"))
missing = []


def word_ipa(w):
    for d in (gold, silver):
        for key in (w, w.lower()):
            v = d.get(key)
            if v is not None:
                return v["DEFAULT"] if isinstance(v, dict) else v
    missing.append(w)
    return None


def phonemize(text):
    """words -> IPA by the dictionaries; punctuation kept; a word in neither dictionary is dropped (counted in `missing`)."""
    out = []
    for tok in re.findall(r"[A-Za-z']+|[,.:;!?]", text):
        if re.match(r"[A-Za-z']", tok):
            ipa = word_ipa(tok)
            if ipa:
                out.append(("w", ipa))
        else:
            out.append(("p", tok))
    s = ""
    for kind, v in out:
        if kind == "p":
            s += v
        else:
            s += (" " if s and not s.endswith(" ") else "") + v
        if kind == "p":
            s += " "
    return s.strip()


def ids_of(ipa):
    return [0] + [vocab[c] for c in ipa if c in vocab] + [0]


def spin(_):
    t = time.time()
    while time.time() - t < 3600:
        pass


def main():
    graph, threads, repeats = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    spinners = int(sys.argv[sys.argv.index("--spin") + 1]) if "--spin" in sys.argv else 0
    dyn = graph in ("dyn", "dynint8")
    path = {"realtime": "kokoro-e2e-realtime.onnx", "full": "kokoro-e2e.onnx", "dyn": "kokoro-v1.0.onnx", "dynint8": "kokoro-v1.0.int8.onnx"}[graph]
    cap = {"realtime": 72000, "full": 120000}.get(graph, 10**9)
    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    t0 = time.perf_counter()
    sess = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
    load_s = time.perf_counter() - t0
    voice = np.fromfile("voices/am_michael.bin", dtype=np.float32).reshape(1, 256)
    styles = np.load("voices-v1.0.bin")["am_michael"] if dyn else None
    rng = np.random.default_rng(1)

    def run(ids):
        if dyn:  # the same weights as a dynamic-shape export: the sequence is its own length, nothing is padded, the voice depends on the length
            t = time.perf_counter()
            out = sess.run(None, {"tokens": np.array([ids], dtype=np.int64), "style": styles[len(ids) - 2], "speed": np.ones(1, np.float32)})
            return time.perf_counter() - t, int(out[0].size)
        n = len(ids)
        x = np.zeros((1, MAX_TOKENS), dtype=np.int64); x[0, :n] = ids
        m = np.zeros((1, MAX_TOKENS), dtype=np.int64); m[0, :n] = 1
        t = time.perf_counter()
        out = sess.run(None, {"input_ids": x, "attention_mask": m, "ref_s": voice,
                              "speed": np.ones(1, np.float32), "random_phases": rng.random((1, 9), dtype=np.float32)})
        return time.perf_counter() - t, int(out[1][0])

    def speak_dyn(ipa):
        """first clause (to the first punctuation, or 8 words) alone, then the rest: what a server that streams sentences would do"""
        words = ipa.split(" ")
        cut = next((k + 1 for k, w in enumerate(words) if w and w[-1] in ",.:;!?" and k >= 1), len(words))
        cut = min(cut, 8)
        pieces = [" ".join(words[:cut])] + ([" ".join(words[cut:])] if cut < len(words) else [])
        calls = []
        for piece in pieces:
            ids = ids_of(piece)
            if len(ids) > 500: ids = ids[:499] + [0]
            dt, samples = run(ids)
            calls.append(("ok", dt, samples))
        return calls

    def speak(ipa):
        if dyn:
            return speak_dyn(ipa)
        # split at a word boundary when it does not fit, and again when the audio fills the window (a "retry")
        pending, calls = [ipa], []
        while pending:
            piece = pending.pop(0)
            ids = ids_of(piece)
            words = piece.split(" ")
            if len(ids) > MAX_TOKENS - 2 and len(words) > 1:
                half = len(words) // 2
                pending[:0] = [" ".join(words[:half]), " ".join(words[half:])]
                continue
            dt, samples = run(ids)
            if samples >= cap - 240 and len(words) > 1:  # the window is full: the tail was cut, so render it in two
                half = len(words) // 2
                calls.append(("retry", dt, 0))
                pending[:0] = [" ".join(words[:half]), " ".join(words[half:])]
                continue
            calls.append(("ok", dt, samples))
        return calls

    procs = []
    if spinners:
        ctx = mp.get_context("fork")
        procs = [ctx.Process(target=spin, args=(i,), daemon=True) for i in range(spinners)]
        for p in procs: p.start()
        time.sleep(2)

    phon = [phonemize(s) for s in SENTENCES]
    for p in phon[:1]:
        speak(p)  # warm-up, discarded
    load_before = open("/proc/loadavg").read().split()[:3]
    rows = []
    for rep in range(repeats):
        for i, (s, ipa) in enumerate(zip(SENTENCES, phon)):
            calls = speak(ipa)
            ok = [c for c in calls if c[0] == "ok"]
            audio_s = sum(c[2] for c in ok) / SR
            compute = sum(c[1] for c in calls)
            first = calls[0][1] if calls[0][0] == "ok" else sum(c[1] for c in calls[:2])
            rows.append(dict(sentence=i + 1, words=len(s.split()), rep=rep, chunks=len(ok), retries=len(calls) - len(ok),
                             first_audio_ms=round(first * 1000), compute_ms=round(compute * 1000), audio_s=round(audio_s, 2),
                             rtf=round(compute / audio_s, 3)))
    # Replies of one to three sentences, rendered one chunk after another and played as soon as each is ready:
    # the first audio, and how often the player would run dry (a gap of more than 50 ms) and for how long in all.
    replies = {"A(1+3)": [1, 3], "B(5+6)": [5, 6], "C(7+8)": [7, 8], "D(2+4+9)": [2, 4, 9], "E(10)": [10]}
    reply_rows = []
    for rep in range(repeats):
        for name, idx in replies.items():
            calls = [c for i in idx for c in speak(phon[i - 1])]
            ready, first, play_end, stalls, gap = 0.0, None, 0.0, 0, 0.0
            for kind, dt, samples in calls:
                ready += dt
                if kind != "ok":
                    continue
                if first is None:
                    first, play_end = ready, ready + samples / SR
                    continue
                if ready > play_end + 0.05:
                    stalls += 1; gap += ready - play_end
                start = max(ready, play_end)
                play_end = start + samples / SR
            audio = sum(c[2] for c in calls if c[0] == "ok") / SR
            reply_rows.append(dict(reply=name, rep=rep, first_audio_ms=round(first * 1000), audio_s=round(audio, 1),
                                   render_s=round(ready, 1), stalls=stalls, gap_s=round(gap, 1)))
    load_after = open("/proc/loadavg").read().split()[:3]
    for p in procs: p.terminate()

    print(json.dumps(dict(graph=graph, threads=threads, spinners=spinners, load_before=load_before, load_after=load_after,
                          model_load_s=round(load_s, 2), missing_words=sorted(set(missing)))))
    print("sent words chunks retries  first_audio_ms(med)  compute_ms(med)  audio_s  RTF(med)")
    for i in range(len(SENTENCES)):
        r = [x for x in rows if x["sentence"] == i + 1]
        med = lambda k: statistics.median(x[k] for x in r)
        print(f"{i+1:>4} {r[0]['words']:>5} {r[0]['chunks']:>6} {r[0]['retries']:>7}  {med('first_audio_ms'):>18.0f}  {med('compute_ms'):>14.0f}  {r[0]['audio_s']:>7}  {med('rtf'):>8.3f}")
    fa = [x["first_audio_ms"] for x in rows]; rt = [x["rtf"] for x in rows]
    print(f"ALL  first_audio_ms median {statistics.median(fa):.0f} worst {max(fa)}  rtf median {statistics.median(rt):.3f} worst {max(rt):.3f}")
    print("reply        first_audio_ms(med)  audio_s  render_s  stalls(med)  stalled_s(med)")
    for name in replies:
        r = [x for x in reply_rows if x["reply"] == name]
        m = lambda k: statistics.median(x[k] for x in r)
        print(f"{name:<12} {m('first_audio_ms'):>18.0f}  {r[0]['audio_s']:>7}  {m('render_s'):>8.1f}  {m('stalls'):>11.0f}  {m('gap_s'):>14.1f}")
    allst = [x["stalls"] for x in reply_rows]
    print(f"REPLIES stalls per reply median {statistics.median(allst):.0f} worst {max(allst)}; first_audio median {statistics.median(x['first_audio_ms'] for x in reply_rows):.0f} ms")
    print("ROWS " + json.dumps(rows))


if __name__ == "__main__":
    main()
