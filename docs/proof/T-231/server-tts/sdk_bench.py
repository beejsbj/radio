"""T-231 follow-up: the phone's two Kokoro graphs on bjslab, chunked the way speech-core chunks (read from its Apache-2.0 source):
text -> sentences -> packed into chunks of at most BUDGET phoneme tokens (clauses, then words, when a sentence is bigger) ->
a tail under 12 tokens joins the chunk before it if that stays within HARD -> each chunk is one fixed-window graph call ->
a call whose audio reaches the safe limit is thrown away and its text split in two (a retry).
Usage: sdk_bench.py GRAPH THREADS REPEATS     (GRAPH: realtime | full).  Synthetic text only; audio is discarded.

Attribution: the chunking (the token budgets, the sentence/clause/word packing, the short-tail merge and the retry rule)
follows soniqo/speech-core, Apache-2.0: src/models/kokoro/kokoro_tts.cpp and text_chunker.cpp, as read on its default
branch on 2026-12-14 (the commit was not recorded). I read that source and wrote this Python in my own words; none of it is copied.
The sentences, the phonemizer lookup, the timing and the tables are my own.

Inputs, all read from the current folder (fetched at the app's pinned revision b561586381f1b212a8d6bd2a46483e04f54f4ebf of
huggingface.co/soniqo/Kokoro-82M-ONNX): kokoro-e2e-realtime.onnx (GRAPH realtime) or kokoro-e2e.onnx plus kokoro-e2e.onnx.data
(GRAPH full), vocab_index.json, us_gold.json, us_silver.json and voices/am_michael.bin. Needs a virtualenv with onnxruntime and
numpy, and Linux (it reads /proc/loadavg).
"""
import json, re, statistics, sys, time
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
REPLIES = {"A(1+3)": [1, 3], "B(5+6)": [5, 6], "C(7+8)": [7, 8], "D(2+4+9)": [2, 4, 9], "E(10)": [10]}
SR, MAXTOK = 24000, 128
PROFILE = {"realtime": dict(budget=28, hard=33, window=72000, safe=67200, path="kokoro-e2e-realtime.onnx"),
           "full": dict(budget=56, hard=64, window=120000, safe=115200, path="kokoro-e2e.onnx")}

vocab = json.load(open("vocab_index.json"))["vocab"]
gold, silver = json.load(open("us_gold.json")), json.load(open("us_silver.json"))


def word_ipa(w):
    for d in (gold, silver):
        for k in (w, w.lower()):
            v = d.get(k)
            if v is not None:
                return v["DEFAULT"] if isinstance(v, dict) else v
    return None


def phonemize(text):
    s = ""
    for tok in re.findall(r"[A-Za-z']+|[,.:;!?]", text):
        if tok[0].isalpha() or tok[0] == "'":
            ipa = word_ipa(tok)
            if ipa:
                s += (" " if s and not s.endswith(" ") else "") + ipa
        else:
            s += tok + " "
    return s.strip()


def ntok(text):
    return len([c for c in phonemize(text) if c in vocab])


def split_after(text, enders):
    out, cur = [], ""
    for i, ch in enumerate(text):
        cur += ch
        if ch in enders and (i + 1 == len(text) or text[i + 1] == " "):
            out.append(cur.strip()); cur = ""
    if cur.strip():
        out.append(cur.strip())
    return out


def pack(units, budget, level, out):
    acc = ""
    for u in units:
        cand = (acc + " " + u).strip()
        if ntok(cand) <= budget:
            acc = cand; continue
        if acc:
            out.append(acc); acc = ""
        if ntok(u) <= budget:
            acc = u; continue
        finer = split_after(u, ",;:") if level == 0 else u.split()
        if len(finer) <= 1:
            finer = u.split()
        pack(finer, budget, level + 1, out)
    if acc:
        out.append(acc)


def chunk(text, budget, hard, min_tail=12):
    out = []
    pack(split_after(text, ".!?"), budget, 0, out)
    if len(out) >= 2 and ntok(out[-1]) < min_tail and ntok(out[-2] + " " + out[-1]) <= hard:
        out[-2:] = [out[-2] + " " + out[-1]]
    return out


def split_two(text):
    """the retry: the cut that leaves both halves at least 6 tokens, preferring a sentence end, then a clause end, then a space, then the most even."""
    best, score = None, None
    for i in range(1, len(text)):
        l, r = text[:i].strip(), text[i:].strip()
        if not l or not r or ntok(l) < 6 or ntok(r) < 6:
            continue
        before, after = text[i - 1], text[i]
        rank = 3
        if before in ".!?" and after == " ":
            rank = 0
        elif before in ",;:" and after == " ":
            rank = 1
        elif before == " " or after == " ":
            rank = 2
        s = (rank, max(ntok(l), ntok(r)), abs(ntok(l) - ntok(r)))
        if score is None or s < score:
            best, score = (l, r), s
    return best


def main():
    graph, threads, repeats = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    P = PROFILE[graph]
    so = ort.SessionOptions(); so.intra_op_num_threads = threads; so.inter_op_num_threads = 1
    sess = ort.InferenceSession(P["path"], so, providers=["CPUExecutionProvider"])
    voice = np.fromfile("voices/am_michael.bin", dtype=np.float32).reshape(1, 256)
    rng = np.random.default_rng(1)

    def call(text):
        ids = [0] + [vocab[c] for c in phonemize(text) if c in vocab] + [0]
        x = np.zeros((1, MAXTOK), np.int64); x[0, :len(ids)] = ids
        m = np.zeros((1, MAXTOK), np.int64); m[0, :len(ids)] = 1
        t = time.perf_counter()
        out = sess.run(None, {"input_ids": x, "attention_mask": m, "ref_s": voice, "speed": np.ones(1, np.float32),
                              "random_phases": rng.random((1, 9), dtype=np.float32)})
        return time.perf_counter() - t, int(out[1][0])

    def synth(text, depth, calls):
        n = ntok(text)
        if n <= P["hard"]:
            dt, samples = call(text)
            if samples < P["safe"]:
                calls.append(("ok", dt, samples, n)); return
            calls.append(("retry", dt, 0, n))
        if depth >= 4 or n <= 12:
            return
        pieces = split_two(text)
        if not pieces:
            return
        for p in pieces:
            synth(p, depth + 1, calls)

    def speak(text):
        calls = []
        for c in chunk(text, P["budget"], P["hard"]):
            synth(c, 0, calls)
        return calls

    def play(calls):
        ready, first, play_end, stalls, gap = 0.0, None, 0.0, 0, 0.0
        for kind, dt, samples, _n in calls:
            ready += dt
            if kind != "ok":
                continue
            if first is None:
                first, play_end = ready, ready + samples / SR; continue
            if ready > play_end + 0.05:
                stalls += 1; gap += ready - play_end
            play_end = max(ready, play_end) + samples / SR
        audio = sum(c[2] for c in calls if c[0] == "ok") / SR
        return dict(first_ms=round((first or 0) * 1000), render_s=round(ready, 1), audio_s=round(audio, 1), stalls=stalls,
                    gap_s=round(gap, 1), chunks=sum(1 for c in calls if c[0] == "ok"), retries=sum(1 for c in calls if c[0] == "retry"),
                    tokens=[c[3] for c in calls])

    speak(SENTENCES[0])  # warm-up
    load = open("/proc/loadavg").read().split()[:3]
    print(json.dumps(dict(graph=graph, threads=threads, profile={k: v for k, v in P.items() if k != "path"}, load_before=load)))
    for label, items in (("sentence", {f"s{i+1}": [i + 1] for i in range(10)}), ("reply", REPLIES)):
        print(f"--- {label}s: first audio, stalls, chunks and retries per {label} (median of {repeats})  [token counts of the first run's calls]")
        for name, idx in items.items():
            text = " ".join(SENTENCES[i - 1] for i in idx)
            runs = [play(speak(text)) for _ in range(repeats)]
            med = lambda k: statistics.median(r[k] for r in runs)
            r0 = runs[0]
            print(f"{name:<9} words {len(text.split()):>3}  chunks {r0['chunks']} retries {r0['retries']}  first {med('first_ms'):>6.0f} ms  audio {r0['audio_s']:>5} s  render {med('render_s'):>5.1f} s  stalls {med('stalls'):>2.0f} ({med('gap_s'):.1f} s)  tokens {r0['tokens']}")
    print("load_after", open("/proc/loadavg").read().split()[:3])


if __name__ == "__main__":
    main()
