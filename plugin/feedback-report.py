#!/usr/bin/env python3
"""Group the feedback intake's records by the arrangement calls ran with (T-214).

For the agent tuning Radio (docs/feedback-grouping.md). Reads the store the plugin keeps on bjslab
and prints, for each arrangement of Feel settings: how many calls, taps (good and off), markers,
and the turns' end-of-turn latency and time to first audio (median and 90th percentile). Then it
lists every "felt off" moment by record id.

Burooj's words stay where they are: transcripts are printed only with --show-transcripts, for the
agent reading on bjslab, and never belong in a ticket.

    python3 plugin/feedback-report.py                       # ~/.hermes/plugin-data/cockpit/feedback
    python3 plugin/feedback-report.py --since 2026-12-14 --store DIR
    python3 plugin/feedback-report.py --json                # the same, as JSON
"""

from __future__ import annotations

import argparse
import json
import statistics
import sys
from collections import defaultdict
from pathlib import Path

DEFAULT_STORE = Path.home() / ".hermes" / "plugin-data" / "cockpit" / "feedback"


def load(store: Path, since: str | None) -> list[dict]:
    records = []
    if not store.is_dir():
        return records
    for day in sorted(p for p in store.iterdir() if p.is_dir()):
        if since and day.name < since:
            continue
        for path in sorted(day.glob("*.json")):
            try:
                records.append(json.loads(path.read_text("utf-8")))
            except (OSError, json.JSONDecodeError):
                print(f"skipping unreadable record {path.name}", file=sys.stderr)
    return records


def arrangement(settings: dict) -> str:
    """The settings that make an arrangement, as one stable line. The pause only counts when it ends turns."""
    shown = dict(settings)
    if shown.get("end_of_turn") != "pause" or not shown.get("hands_free"):
        shown.pop("pause_ms", None)
    if not shown.get("hands_free"):
        shown.pop("end_of_turn", None)
    return ", ".join(f"{k}={shown[k]}" for k in sorted(shown))


def spread(values: list[int]) -> dict | None:
    if not values:
        return None
    ordered = sorted(values)
    p90 = ordered[min(len(ordered) - 1, round(0.9 * (len(ordered) - 1)))]
    return {"n": len(ordered), "median": int(statistics.median(ordered)), "p90": p90}


def group(records: list[dict]) -> dict:
    groups: dict[str, dict] = defaultdict(lambda: {"calls": set(), "good": 0, "off": 0, "markers": [],
                                                   "end_of_turn_ms": [], "first_audio_ms": [], "outcomes": defaultdict(int)})
    for record in records:
        g = groups[arrangement(record.get("settings", {}))]
        g["calls"].add(record.get("call_id"))
        if record["kind"] == "tap":
            g["good" if record.get("felt") == "good" else "off"] += 1
        elif record["kind"] == "marker":
            g["markers"].append(record)
        elif record["kind"] == "timings":
            for turn in record.get("turns", []):
                g["outcomes"][turn["outcome"]] += 1
                if turn.get("end_of_turn_ms") is not None:
                    g["end_of_turn_ms"].append(turn["end_of_turn_ms"])
                if turn.get("first_audio_ms") is not None:
                    g["first_audio_ms"].append(turn["first_audio_ms"])
    return groups


def summary(groups: dict, show_transcripts: bool) -> list[dict]:
    out = []
    for name, g in sorted(groups.items(), key=lambda kv: -len(kv[1]["calls"])):
        entry = {
            "arrangement": name,
            "calls": len(g["calls"]),
            "felt_good": g["good"],
            "felt_off": g["off"],
            "markers": len(g["markers"]),
            "end_of_turn_ms": spread(g["end_of_turn_ms"]),
            "first_audio_ms": spread(g["first_audio_ms"]),
            "outcomes": dict(g["outcomes"]),
            "moments": [],
        }
        for mark in g["markers"]:
            moment = {"record_id": mark["record_id"], "at": mark["at"], "bot": mark["bot"],
                      "lines": len(mark.get("transcript", []))}
            if show_transcripts:
                moment["transcript"] = [f"{line['speaker']}: {line['text']}" for line in mark.get("transcript", [])]
            entry["moments"].append(moment)
        out.append(entry)
    return out


def ms(spread_: dict | None) -> str:
    return "none" if not spread_ else f"median {spread_['median']} ms, p90 {spread_['p90']} ms (n={spread_['n']})"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--store", type=Path, default=DEFAULT_STORE)
    parser.add_argument("--since", help="only days on or after YYYY-MM-DD (UTC, the day a record arrived)")
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--show-transcripts", action="store_true",
                        help="print the marked moments' words (read them on bjslab; never paste them into a ticket)")
    args = parser.parse_args(argv)

    report = summary(group(load(args.store, args.since)), args.show_transcripts)
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
        return 0
    if not report:
        print(f"No feedback in {args.store}{' since ' + args.since if args.since else ''}.")
        return 0
    for entry in report:
        print(f"## {entry['arrangement']}")
        print(f"calls {entry['calls']}; felt good {entry['felt_good']}, felt off {entry['felt_off']}; markers {entry['markers']}")
        print(f"end of turn: {ms(entry['end_of_turn_ms'])}")
        print(f"first audio: {ms(entry['first_audio_ms'])}")
        print(f"turns: {', '.join(f'{k} {v}' for k, v in sorted(entry['outcomes'].items())) or 'none'}")
        for moment in entry["moments"]:
            print(f"- felt off at {moment['at']} with {moment['bot']}: {moment['record_id']} ({moment['lines']} lines)")
            for line in moment.get("transcript", []):
                print(f"    {line}")
        print()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
