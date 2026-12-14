"""Median and p90 of end-of-speech to end-of-turn latency, from turn-latency-proof.sh's log.

    python3 -I summarise.py PROOF_LOG [UTTERANCES_TSV]

Reads the `RadioTurnProof` lines of the latency set and prints a Markdown table. p90 is the
nearest-rank 90th percentile. An utterance whose turn ended before its speech did, or never
ended, is listed and counted separately, never folded into the latency figures.

Then, from `RadioVoiceFront`'s call-clock lines (`pause atMs=`, `speech started atMs=`,
`keyword … atMs=`), how late each keyword-spotter hit came. Each call's clock starts at 0, so a hit
is timed only within its own call. As in the call engine (HandsFreeTurns), a hit 600 ms or more
into the stretch being said belongs to that stretch, and is timed against its end (below 0: before
it ended). Any other hit belongs to the stretch before: it is timed against that stretch's end and,
if Burooj had started again, against the start of the next stretch. A transcript that ends in a
command phrase waits 1 s for the spotter; these figures check both limits on the phone.
"""
import re
import statistics
import sys

# HandsFreeTurns.MIN_PHRASE_MS: a hit this far into the stretch being said is counted for it.
MIN_PHRASE_MS = 600

log = open(sys.argv[1], encoding="utf-8", errors="replace").read()
texts = {}
if len(sys.argv) > 2:
    for line in open(sys.argv[2], encoding="utf-8"):
        parts = line.rstrip("\n").split("\t")
        if len(parts) == 3:
            texts[parts[0].split("/")[-1]] = (parts[1], parts[2])

section = log.split("PROOF: turnproof_latency", 1)[-1].split("== ", 1)[0]
rows = re.findall(r'utterance=(\S+) speechEndMs=(-?\d+) (?:turnEndMs=(\d+) latencyMs=(-?\d+)|turnEndMs=none) cutBefore=(\d+) text="([^"]*)"', section)
lat, problems = [], []
print("| # | Synthetic voice | Said | Heard as one turn | End of speech to end of turn (ms) |")
print("|---|---|---|---|---:|")
for name, _, _, latency, cut, heard in rows:
    voice, said = texts.get(name, ("?", "?"))
    ok = latency != "" and cut == "0"
    if ok:
        lat.append(int(latency))
    else:
        problems.append(name)
    print(f"| {name} | {voice} | {said} | {heard} | {latency if ok else 'cut off' if cut != '0' else 'no turn'} |")
lat.sort()
if lat:
    p90 = lat[max(0, -(-9 * len(lat) // 10) - 1)]
    print(f"\n{len(lat)} of {len(rows)} utterances measured: median {statistics.median(lat):.0f} ms, p90 {p90} ms, min {lat[0]} ms, max {lat[-1]} ms.")
if problems:
    print(f"Not measured (cut off or no turn): {', '.join(problems)}")

# Each call's clock starts at 0, and the log holds two calls (logcat is cleared between them), so
# every hit is set only against pauses and speech from its own call's section.
calls = re.split(r"^== \S+  call with proof audio files/(\S+)", log, flags=re.M)
table = []
hits_in_log = len(re.findall(r"keyword (?:\w+ )?atMs=\d+", log))
if hits_in_log and len(calls) < 3:
    # Each call's clock starts at 0, so a hit can only be placed within its own call's section.
    print(f"\nWARNING: {hits_in_log} spotter hit{'s' if hits_in_log != 1 else ''} in the log, but no "
          "`call with proof audio files/` header to say which call each belongs to (a log cut by hand, or from an "
          "older recipe), so none is timed. Use the whole log from turn-latency-proof.sh.")
for directory, body in zip(calls[1::2], calls[2::2]):
    pauses = sorted({int(m) for m in re.findall(r"pause atMs=(\d+)", body)})
    starts = sorted({int(m) for m in re.findall(r"speech started atMs=(\d+)", body)})
    # Debug builds name the command; release builds log the hit's time only.
    for keyword, at in re.findall(r"keyword (?:(\w+) )?atMs=(\d+)", body):
        at = int(at)
        before = max((p for p in pauses if p <= at), default=None)
        started = max((t for t in starts if t <= at), default=None)
        speaking = started is not None and (before is None or started > before)
        if speaking and at - started >= MIN_PHRASE_MS:
            # Said in the stretch being said (the engine's rule): timed against that stretch's end.
            own = min((p for p in pauses if p > at), default=None)
            stretch, after, into = "being said", (at - own if own is not None else None), None
        else:
            stretch, after = "the one before", (at - before if before is not None else None)
            into = at - started if speaking else None
        table.append(f"| {directory} | {keyword or 'hit'} at {at} | {stretch} | "
                     f"{after if after is not None else '?'} | {into if into is not None else '-'} |")
if table:
    print("\n| Call | Spotter hit | Its stretch | After that stretch ended (ms; below 0, before) | Into the next stretch (ms) |")
    print("|---|---|---|---:|---:|")
    print("\n".join(table))
