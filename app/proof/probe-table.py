#!/usr/bin/env python3
"""T-231: turn the speech probe's results (files/probe/<tag>.jsonl) into a table.

    python3 app/proof/probe-table.py DIR [DIR...]

One row per run tag, warm-up lines left out. Median is the middle sample (the mean of the two
middle ones for an even count); worst is the slowest. "Placement" lists the process cpusets and cpu
cgroups seen while replies rendered, and which CPUs the busy threads ran on (share of their ticks).
"""
import json
import pathlib
import statistics
import sys


def load(dirs):
    runs = {}
    for d in dirs:
        for f in sorted(pathlib.Path(d).glob("*.jsonl")):
            for line in f.read_text().splitlines():
                if line.strip():
                    r = json.loads(line)
                    runs.setdefault(r["tag"], []).append(r)
    return runs


def placement(rows):
    cpusets, cgroups, allowed, ticks = set(), set(), set(), {}
    for r in rows:
        p = r.get("placement", {})
        cpusets.update(p.get("cpusets", []))
        cgroups.update(p.get("cpu_cgroups", []))
        allowed.update(p.get("cpus_allowed", []))
        for cpu, t in p.get("busy_cpu_ticks", {}).items():
            ticks[int(cpu)] = ticks.get(int(cpu), 0) + t
    total = sum(ticks.values()) or 1
    little = sum(t for c, t in ticks.items() if c <= 2) / total
    return (
        f"cpuset {'/'.join(sorted(cpusets))}, cpu {'/'.join(sorted(cgroups))}, "
        f"allowed {'/'.join(sorted(allowed))}, {little:.0%} of busy ticks on CPUs 0-2"
    )


def main(dirs):
    runs = load(dirs)
    print("| Run | Replies | Median first audio (ms) | Worst (ms) | Fastest (ms) | Median render (ms) | Median audio (ms) | Real-time factor | Placement |")
    print("|---|---|---|---|---|---|---|---|---|")
    for tag, rows in runs.items():
        timed = [r for r in rows if not r.get("warmup") and r.get("first_audio_ms") is not None]
        failed = [r for r in rows if not r.get("warmup") and r.get("first_audio_ms") is None]
        if not timed:
            print(f"| {tag} | 0 ({len(failed)} failed) | | | | | | | |")
            continue
        first = [r["first_audio_ms"] for r in timed]
        render = [r["render_ms"] for r in timed]
        audio = [r["audio_ms"] for r in timed]
        rtf = statistics.median(r["render_ms"] / max(r["audio_ms"], 1) for r in timed)
        n = f"{len(timed)}" + (f" (+{len(failed)} failed)" if failed else "")
        print(
            f"| {tag} | {n} | {statistics.median(first):.0f} | {max(first)} | {min(first)} | "
            f"{statistics.median(render):.0f} | {statistics.median(audio):.0f} | {rtf:.2f} | {placement(timed)} |"
        )
    print()
    for tag, rows in runs.items():
        timed = [r for r in rows if not r.get("warmup")]
        warm = [r for r in rows if r.get("warmup")]
        print(f"- {tag}: first audio, sorted (s): " + ", ".join(
            f"{r['first_audio_ms'] / 1000:.1f}" for r in sorted(timed, key=lambda r: r.get("first_audio_ms") or 1e12)
            if r.get("first_audio_ms") is not None)
            + (f"; warm-up {warm[0].get('first_audio_ms')} ms" if warm else "")
            + f"; major faults median {statistics.median(r.get('major_faults', 0) for r in timed) if timed else 0:.0f}"
            # Gaps heard in a reply: logged from 2026-12-13 (Sonnet's review); older runs have none.
            + ("; underruns per reply: " + ", ".join(str(r.get("underruns")) for r in timed)
               if any("underruns" in r for r in timed) else "")
            # T-237: gaps counted from the chunks' arrival times, and how long they lasted (ms), per reply.
            + ("; gaps per reply (count/ms): " + ", ".join(f"{r.get('gaps')}/{r.get('gap_ms')}" for r in timed)
               if any("gaps" in r for r in timed) else ""))


if __name__ == "__main__":
    main(sys.argv[1:] or ["."])
