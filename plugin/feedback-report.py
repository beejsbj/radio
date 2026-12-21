#!/usr/bin/env python3
"""Group the feedback intake's records by the arrangement calls ran with (T-214, T-310).

For the agent tuning Radio (docs/feedback-grouping.md). Reads the store the plugin keeps on bjslab
and prints, for each arrangement of Feel settings: how many calls, taps (good and off) and markers;
then the wait Burooj heard (T-310): from his last word to the answer's own first audio, apart from the
first cue and the first progress he heard, split into its parts (end of turn, judge, bot, render), with
the replies' stalls, the misses (no answer, never spoken, cut short, call ended) and every value that
went missing with its cause; the same wait by where the audio went and whether the phone was locked;
then every "felt off" moment by record id, with the turn it was about.

What it never does is invent precision. A wait counted from the turn's end because the phone couldn't
tell when Burooj stopped speaking is an estimate, and is reported apart. A record from before T-310
doesn't say where its wait started, and its turns are reported apart too. A missing value is counted
as missing, never as 0.

New marks keep words only on an explicit request for that mark (T-394). Older records may contain
words by default. A line count says only how many were kept. Words are printed only with
--show-transcripts, for the agent reading on bjslab, and never belong in a ticket.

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

# The cues that say the bot is at work (T-219's "working on it"); the others acknowledge or warn.
PROGRESS = {"working"}

# The parts of a wait, in the order they happen.
PARTS = ("end_of_turn", "judge", "bot", "queued", "render")

# Older intakes kept arbitrary scalar settings. This standalone report must not print
# unknown keys or free text from those records. Keep in sync with cockpit.feedback.
CHOICES = {
    "voice_engine": ("kokoro", "supertonic"), "end_of_turn": ("turn_model", "pause"),
    "barge_in": ("duck_then_judge", "stop_at_once", "off"), "admission": ("isolated", "fast"),
    "without_judge": ("open", "name_only", "name_while_busy"), "mode": ("auto", "direct", "live"),
    "gate": ("conversation",),
}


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
    shown = {key: settings[key] for key, choices in CHOICES.items() if settings.get(key) in choices}
    if isinstance(settings.get("hands_free"), bool):
        shown["hands_free"] = settings["hands_free"]
    for key in ("pause_ms", "turn_model_max_pause_ms", "hold_on_max_ms"):
        if type(settings.get(key)) is int and settings[key] >= 0:
            shown[key] = settings[key]
    if shown.get("end_of_turn") != "pause" or not shown.get("hands_free"):
        shown.pop("pause_ms", None)
    if not shown.get("hands_free"):
        shown.pop("end_of_turn", None)
    return ", ".join(f"{k}={shown[k]}" for k in sorted(shown))


def spread(values: list[int]) -> dict | None:
    """Sample size, median, the tail (90th percentile) and the worst."""
    if not values:
        return None
    ordered = sorted(values)
    p90 = ordered[min(len(ordered) - 1, round(0.9 * (len(ordered) - 1)))]
    return {"n": len(ordered), "median": int(statistics.median(ordered)), "p90": p90, "worst": ordered[-1]}


def t310(turn: dict) -> bool:
    """Whether the turn came from an app that says where its wait started (T-310)."""
    return "missing" in turn


def place(turn: dict) -> str:
    if not t310(turn):
        return "route and lock not recorded (before T-310)"
    locked = turn.get("locked")
    return f"route={turn.get('route') or 'unknown'}, locked={'unknown' if locked is None else str(locked).lower()}"


def _since(turn: dict, at: int | None) -> int | None:
    start = turn.get("speech_ended_at_ms")
    return None if at is None or start is None else at - start


def _first_sounded(turn: dict, names: set[str] | None = None) -> int | None:
    heard = [c["sounded_at_ms"] for c in turn.get("cues", [])
             if c.get("sounded_at_ms") is not None and (names is None or c.get("cue") in names)]
    return min(heard) if heard else None


def _minus(a: int | None, b: int | None) -> int | None:
    return None if a is None or b is None else a - b


class Waits:
    """The waits of a set of turns, kept apart by how well their start is known."""

    def __init__(self) -> None:
        self.wait: list[int] = []            # last word -> answer audio, both observed
        self.estimated: list[int] = []       # turn end -> answer audio: the phone didn't know the last word
        self.before_t310: list[int] = []     # a record that doesn't say which: the start may be the turn end
        self.first_cue: list[int] = []
        self.first_progress: list[int] = []
        self.parts: dict[str, list[int]] = defaultdict(list)
        self.stall_counts: list[int] = []
        self.stall_ms: list[int] = []
        self.uncounted = 0
        self.outcomes: dict[str, int] = defaultdict(int)
        self.interrupted = 0
        self.missing: dict[str, int] = defaultdict(int)
        self.turns = 0

    def add(self, turn: dict) -> None:
        self.turns += 1
        self.outcomes[turn["outcome"]] += 1
        if turn.get("end_of_turn_ms") is not None:
            self.parts["end_of_turn"].append(turn["end_of_turn_ms"])
        first = turn.get("first_audio_ms")
        if not t310(turn):
            if first is not None:
                self.before_t310.append(first)
            return
        if first is not None:
            (self.wait if turn.get("wait_from") == "speech_end" else self.estimated).append(first)
        for name, value in (("first_cue", _since(turn, _first_sounded(turn))),
                            ("first_progress", _since(turn, _first_sounded(turn, PROGRESS)))):
            if value is not None:
                getattr(self, name).append(value)
        for name, value in (("judge", _minus(turn.get("sent_at_ms"), turn.get("turn_ended_at_ms"))),
                            ("bot", _minus(turn.get("bot_done_at_ms"), turn.get("sent_at_ms"))),
                            ("queued", _minus(turn.get("speak_at_ms"), turn.get("bot_done_at_ms"))),
                            ("render", _minus(turn.get("first_audio_at_ms"), turn.get("speak_at_ms")))):
            if value is not None:
                self.parts[name].append(value)
        if turn.get("first_audio_at_ms") is not None:
            if turn.get("stalls") is None:
                self.uncounted += 1
            else:
                self.stall_counts.append(turn["stalls"])
                if turn["stalls"] > 0 and turn.get("stall_ms") is not None:
                    self.stall_ms.append(turn["stall_ms"])
        if turn.get("playback_end") == "stopped":
            self.interrupted += 1
        for measure, cause in turn.get("missing", {}).items():
            self.missing[f"{measure}: {cause}"] += 1

    def summary(self) -> dict:
        return {
            "turns": self.turns,
            "wait_ms": spread(self.wait),
            "wait_estimated_ms": spread(self.estimated),
            "wait_before_t310_ms": spread(self.before_t310),
            "first_cue_ms": spread(self.first_cue),
            "first_progress_ms": spread(self.first_progress),
            "parts_ms": {name: spread(self.parts[name]) for name in PARTS if self.parts.get(name)},
            "stalls": {
                "replies_counted": len(self.stall_counts),
                "replies_stalled": sum(1 for c in self.stall_counts if c > 0),
                "stalls": sum(self.stall_counts),
                "stall_ms": spread(self.stall_ms),
                "replies_not_counted": self.uncounted,
            },
            "outcomes": dict(self.outcomes),
            "interrupted": self.interrupted,
            "missing": dict(sorted(self.missing.items())),
        }


def group(records: list[dict]) -> dict:
    groups: dict[str, dict] = defaultdict(lambda: {"calls": set(), "good": 0, "off": 0, "markers": [],
                                                   "waits": Waits(), "places": defaultdict(Waits)})
    for record in records:
        g = groups[arrangement(record.get("settings", {}))]
        g["calls"].add(record.get("call_id"))
        if record["kind"] == "tap":
            g["good" if record.get("felt") == "good" else "off"] += 1
        elif record["kind"] == "marker":
            g["markers"].append(record)
        elif record["kind"] == "timings":
            for turn in record.get("turns", []):
                g["waits"].add(turn)
                g["places"][place(turn)].add(turn)
    return groups


def turns_by_id(records: list[dict]) -> dict[tuple[str, str], dict]:
    return {(r.get("call_id"), t.get("turn_id")): t
            for r in records if r["kind"] == "timings" for t in r.get("turns", [])}


def about(mark: dict, turns: dict) -> dict:
    """The turn a marker was about, as its timings say, or why it can't be named."""
    if "during" not in mark:
        return {"turn": "not recorded (marker from before T-310)"}
    moment = {"during": mark["during"], "mode": mark.get("mode"), "route": mark.get("route"), "locked": mark.get("locked"),
              "turn_id": mark.get("turn_id")}
    if mark.get("turn_id") is None:
        moment["turn"] = "none sent yet"
        return moment
    turn = turns.get((mark.get("call_id"), mark["turn_id"]))
    if turn is None:
        moment["turn"] = "its timings are not in this window"
        return moment
    moment["turn"] = {k: turn.get(k) for k in ("outcome", "first_audio_ms", "wait_from", "stalls", "stall_ms", "playback_end")}
    return moment


def summary(records: list[dict], show_transcripts: bool) -> list[dict]:
    groups = group(records)
    turns = turns_by_id(records)
    out = []
    for name, g in sorted(groups.items(), key=lambda kv: -len(kv[1]["calls"])):
        waits = g["waits"].summary()
        entry = {
            "arrangement": name,
            "calls": len(g["calls"]),
            "felt_good": g["good"],
            "felt_off": g["off"],
            "markers": len(g["markers"]),
            "end_of_turn_ms": waits["parts_ms"].get("end_of_turn"),
            **{k: v for k, v in waits.items()},
            "by_place": {p: _place_summary(w) for p, w in sorted(g["places"].items())},
            "moments": [],
        }
        for mark in g["markers"]:
            moment = {"record_id": mark["record_id"], "at": mark["at"], "bot": mark["bot"],
                      "lines": len(mark.get("transcript", [])), **about(mark, turns)}
            if show_transcripts:
                moment["transcript"] = []
                for line in mark.get("transcript", []):
                    # The pre-T-302 Live label. The mark's bot may itself be Hermes.
                    speaker = "radio" if line["speaker"] == "hermes" else line["speaker"]
                    moment["transcript"].append(f"{speaker}: {line['text']}")
            entry["moments"].append(moment)
        out.append(entry)
    return out


def _place_summary(w: Waits) -> dict:
    s = w.summary()
    misses = sum(n for outcome, n in s["outcomes"].items() if outcome != "spoken")
    return {"turns": s["turns"], "wait_ms": s["wait_ms"], "wait_estimated_ms": s["wait_estimated_ms"],
            "wait_before_t310_ms": s["wait_before_t310_ms"], "replies_stalled": s["stalls"]["replies_stalled"],
            "replies_counted": s["stalls"]["replies_counted"], "misses": misses, "interrupted": s["interrupted"]}


def ms(spread_: dict | None) -> str:
    if not spread_:
        return "none"
    return f"median {spread_['median']} ms, p90 {spread_['p90']} ms, worst {spread_['worst']} ms (n={spread_['n']})"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--store", type=Path, default=DEFAULT_STORE)
    parser.add_argument("--since", help="only days on or after YYYY-MM-DD (UTC, the day a record arrived)")
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--show-transcripts", action="store_true",
                        help="print the marked moments' words (read them on bjslab; never paste them into a ticket)")
    args = parser.parse_args(argv)

    records = load(args.store, args.since)
    report = summary(records, args.show_transcripts)
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
        return 0
    if not report:
        print(f"No feedback in {args.store}{' since ' + args.since if args.since else ''}.")
        return 0
    devices: dict[str, int] = defaultdict(int)
    for record in records:
        devices[record.get("device", "unknown")] += 1
    print("records by device: " + ", ".join(f"{d} {n}" for d, n in sorted(devices.items())))
    print()
    for entry in report:
        print(f"## {entry['arrangement']}")
        print(f"calls {entry['calls']}; felt good {entry['felt_good']}, felt off {entry['felt_off']}; markers {entry['markers']}")
        print(f"wait, last word to answer audio: {ms(entry['wait_ms'])}")
        if entry["wait_estimated_ms"]:
            print(f"wait from the turn's end (estimated start): {ms(entry['wait_estimated_ms'])}")
        if entry["wait_before_t310_ms"]:
            print(f"first audio, records from before T-310 (start may be the turn's end): {ms(entry['wait_before_t310_ms'])}")
        print(f"first cue heard: {ms(entry['first_cue_ms'])}")
        print(f"first progress heard: {ms(entry['first_progress_ms'])}")
        for part, spread_ in entry["parts_ms"].items():
            print(f"  {part.replace('_', ' ')}: {ms(spread_)}")
        st = entry["stalls"]
        print(f"stalls: {st['replies_stalled']} of {st['replies_counted']} counted replies stalled, {st['stalls']} stalls, "
              f"stall time {ms(st['stall_ms'])}; {st['replies_not_counted']} replies not counted")
        print(f"turns: {', '.join(f'{k} {v}' for k, v in sorted(entry['outcomes'].items())) or 'none'}; "
              f"cut short {entry['interrupted']}")
        if entry["missing"]:
            print("missing: " + ", ".join(f"{k} ({v})" for k, v in entry["missing"].items()))
        for where, w in entry["by_place"].items():
            # The measured wait first; an estimated or pre-T-310 one only beside it, never in its place (T-351).
            other = "".join(f"; {label} {ms(w[key])}" for key, label in (
                ("wait_estimated_ms", "estimated from the turn's end"), ("wait_before_t310_ms", "before T-310")) if w[key])
            print(f"- {where}: {w['turns']} turns, wait {ms(w['wait_ms'])}{other}; stalled {w['replies_stalled']} of "
                  f"{w['replies_counted']}; misses {w['misses']}, cut short {w['interrupted']}")
        for moment in entry["moments"]:
            turn = moment["turn"]
            on = f"on {moment.get('turn_id') or 'no turn'}"
            if moment.get("during") == "listening" and moment.get("turn_id"):
                # Burooj talking, or a quiet call: the newest turn sent before the mark, not certainly its subject.
                on = f"(not waiting or hearing a reply) {on}, the newest turn before it, which it may not be about"
            if isinstance(turn, dict):
                said = (f"{moment['during']} {on}: {turn['outcome']}, wait {turn['first_audio_ms']} ms "
                        f"from {turn['wait_from']}, stalls {turn['stalls']} ({turn['stall_ms']} ms), playback {turn['playback_end']}")
            elif "during" in moment:
                said = f"{moment['during']} {on}: {turn}"
            else:
                said = turn
            # Since T-394 a mark keeps its words only when Burooj asked for that mark; say which, never the words.
            words = f"words kept, {moment['lines']} lines" if moment["lines"] else "no words kept"
            print(f"- felt off at {moment['at']} with {moment['bot']}: {moment['record_id']} ({words}); {said}")
            for line in moment.get("transcript", []):
                print(f"    {line}")
        print()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
