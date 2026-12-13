#!/usr/bin/env python3
"""T-219: median and worst event-to-cue-start times, from the app's cue_played / cue_presented log lines.

    python3 app/proof/cue-latency-table.py cue-latency-logcat.txt
"""
import re
import statistics
import sys
from collections import defaultdict

first, presented = defaultdict(list), defaultdict(list)
for line in open(sys.argv[1], errors="replace"):
    if m := re.search(r"cue_played label=(\S+) .*event_to_first_frame_ms=([\d.]+)", line):
        first[m[1]].append(float(m[2]))
    if m := re.search(r"cue_presented label=(\S+) .*event_to_presented_ms=(-?[\d.]+)", line):
        presented[m[1]].append(float(m[2]))

def row(name, xs):
    if not xs:
        return f"| {name} | 0 | - | - | - |"
    return f"| {name} | {len(xs)} | {statistics.median(xs):.1f} | {max(xs):.1f} | {min(xs):.1f} |"

for title, data in (("event -> first cue frame written to the audio track", first),
                    ("event -> first cue frame presented by the audio system (AudioTrack.getTimestamp)", presented)):
    print(f"\n### {title} (ms)\n\n| cue | runs | median | worst | best |\n|---|---|---|---|---|")
    for k in sorted(data):
        print(row(k, data[k]))
    allx = [x for v in data.values() for x in v]
    print(row("**all cues**", allx))
