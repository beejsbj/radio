#!/usr/bin/env python3
"""Turn the bake-off's results.json into the table the research note commits.

    python3 app/proof/bakeoff-table.py results.json

Time to first audio is measured from the request to the first buffer the engine hands back, over
the same ten replies for every engine and several rounds each. Median is the middle sample; p90 is
the nearest rank (the same arithmetic as TimingStats.kt).
"""
import json
import math
import statistics
import sys
from collections import defaultdict


def percentile(samples, percent):
    ordered = sorted(samples)
    return ordered[max(1, math.ceil(percent / 100 * len(ordered))) - 1]


def main(path):
    data = json.load(open(path))
    by_engine = defaultdict(list)
    for s in data["samples"]:
        by_engine[s["engine"]].append(s)
    print(f"device: {data['device']} (Android {data['android']}), {data['rounds']} rounds, {len(data['replies'])} replies")
    print()
    print("| Engine | Samples | Median first audio (ms) | p90 first audio (ms) | Fastest | Slowest | Median total (ms) | Median audio (ms) | Real-time factor | Median chunks |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for engine, rows in sorted(by_engine.items()):
        first = [r["first_audio_ms"] for r in rows]
        total = [r["total_ms"] for r in rows]
        audio = [r["audio_ms"] for r in rows]
        rtf = statistics.median(t / a for t, a in zip(total, audio))
        print(f"| {engine} | {len(rows)} | {statistics.median(first):.0f} | {percentile(first, 90):.0f} | {min(first):.0f} | {max(first):.0f} "
              f"| {statistics.median(total):.0f} | {statistics.median(audio):.0f} | {rtf:.2f} | {statistics.median(r['chunks'] for r in rows):.0f} |")
    print()
    print("Per reply, median first audio (ms):")
    print()
    engines = sorted(by_engine)
    print("| Reply | " + " | ".join(engines) + " |")
    print("|---|" + "---|" * len(engines))
    for i, text in enumerate(data["replies"], 1):
        cells = []
        for engine in engines:
            xs = [r["first_audio_ms"] for r in by_engine[engine] if r["reply"] == i]
            cells.append(f"{statistics.median(xs):.0f}")
        print(f"| {i}. {text[:60]}{'…' if len(text) > 60 else ''} | " + " | ".join(cells) + " |")
    print()
    print("Start of a call (pipeline load, then the first request), median over rounds (ms):")
    print()
    print("| Engine | Load models | First request after load |")
    print("|---|---|---|")
    loads = defaultdict(list)
    for l in data["loads"]:
        loads[l["engine"]].append(l)
    for engine, rows in sorted(loads.items()):
        print(f"| {engine} | {statistics.median(r['load_ms'] for r in rows):.0f} | {statistics.median(r['first_request_ms'] for r in rows):.0f} |")


main(sys.argv[1])
