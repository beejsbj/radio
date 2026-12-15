#!/usr/bin/env python3
"""T-310's scripted report: synthetic calls through the real feedback intake into a throwaway store,
then plugin/feedback-report.py over it. SCRIPTED, not measured: every number here is made up to
exercise the report (a speaker call against a locked Bluetooth one, a stall, an estimated start, a
record from before T-310). Device numbers are in README.md, apart.

    ~/.hermes/hermes-agent/venv/bin/python docs/proof/T-310/scripted-report.py

from the repository root. It imports the plugin, which needs aiohttp: use the Python plugin/test.sh
uses, Hermes Agent's venv where it is installed; elsewhere, run plugin/test.sh once (it installs
aiohttp into plugin/.testdeps) and then `PYTHONPATH=plugin/.testdeps python3 docs/proof/T-310/scripted-report.py`.
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "plugin"))

from cockpit import feedback  # noqa: E402

FIXTURES = ROOT / "contract" / "fixtures" / "v0"


def fixture(name: str) -> dict:
    return json.loads((FIXTURES / name).read_text("utf-8"))


def turn(call: str, n: int, *, bot_ms: int, render_ms: int, stall_ms: int = 0, end: str = "finished",
         route: str = "bluetooth", locked: bool = True, answered: bool = True, speech_end: int | None = 2_000) -> dict:
    """One synthetic turn whose times agree with each other: Burooj stops at 2 s, the turn ends 550 ms
    later and goes at once, the bot takes [bot_ms], the voice [render_ms] to start."""
    turn_end = 2_550
    done = turn_end + bot_ms
    cues = [{"cue": "heard_you", "asked_at_ms": turn_end, "sounded_at_ms": turn_end + 40}]
    if bot_ms > 1_500:
        cues.append({"cue": "working", "asked_at_ms": turn_end + 1_000, "sounded_at_ms": turn_end + 1_040})
    first = done + render_ms if answered else None
    if answered and bot_ms > 1_500:
        cues.append({"cue": "done", "asked_at_ms": done, "sounded_at_ms": done + 40})
    start = speech_end if speech_end is not None else turn_end
    missing = {} if answered else {"speak": "no_answer", "answer": "no_answer", "playback_end": "no_answer", "stalls": "no_answer"}
    if speech_end is None:
        missing["speech_end"] = "not_reported"
    return {
        "turn_id": f"{call}-turn-{n}", "bot": "otto", "speech_ended_at_ms": speech_end, "turn_ended_at_ms": turn_end,
        "sent_at_ms": turn_end, "first_audio_at_ms": first,
        "end_of_turn_ms": None if speech_end is None else turn_end - speech_end,
        "first_audio_ms": None if first is None else first - start, "outcome": "spoken" if answered else "no_answer",
        "bot_started_at_ms": turn_end + 80, "bot_done_at_ms": done, "speak_at_ms": done if answered else None,
        "wait_from": None if first is None else ("speech_end" if speech_end is not None else "turn_end"), "cues": cues,
        "playback_ended_at_ms": first + 3_000 + stall_ms if answered else None, "playback_end": end if answered else None,
        "stalls": (1 if stall_ms else 0) if answered else None, "stall_ms": stall_ms if answered else None,
        "route": route, "locked": locked, "missing": missing,
    }


def main() -> int:
    timings = fixture("feedback-timings.json")
    records = [timings, fixture("feedback-marker.json"), {**fixture("feedback-timings-t214.json"), "record_id": "fb_time_t214"},
               {**fixture("feedback-marker-t214.json"), "record_id": "fb_mark_t214"}]
    # Ten speaker turns, unlocked: the bot takes 1 to 1.9 s, the voice 300 ms to start, no stalls.
    speaker = [turn("c_speaker", i, bot_ms=1_000 + 100 * i, render_ms=300, route="speaker", locked=False) for i in range(10)]
    # Ten locked Bluetooth turns: the same bot, a slower start, every third reply stalls, one cut short, one unanswered.
    bluetooth = [turn("c_bt", i, bot_ms=1_000 + 100 * i, render_ms=1_500, stall_ms=1_200 if i % 3 == 0 else 0,
                      end="stopped" if i == 4 else "finished") for i in range(9)]
    bluetooth.append(turn("c_bt", 9, bot_ms=20_000, render_ms=0, answered=False))
    # One turn whose last word the phone didn't know: an estimated start.
    estimated = [turn("c_estimate", 1, bot_ms=3_000, render_ms=300, speech_end=None)]
    # A mark made in the locked call's stall.
    mark = {**fixture("feedback-marker.json"), "record_id": "fb_mark_bt", "call_id": "c_bt", "turn_id": "c_bt-turn-3",
            "during": "playing"}
    for record_id, call, turns in (("fb_time_speaker", "c_speaker", speaker), ("fb_time_bt", "c_bt", bluetooth),
                                   ("fb_time_estimate", "c_estimate", estimated)):
        records.append({**timings, "record_id": record_id, "call_id": call, "turns": turns})
    records.append(mark)

    with tempfile.TemporaryDirectory() as tmp:
        store = feedback.FeedbackStore(Path(tmp) / "feedback")
        for record in records:
            store.save(feedback.validate(record), "scripted")
        report = subprocess.run([sys.executable, "-I", str(ROOT / "plugin" / "feedback-report.py"), "--store", str(store.root)],
                                capture_output=True, text=True, check=True)
    print("SCRIPTED: synthetic records only, through the real intake; no device, no real call.\n")
    print(report.stdout)
    return 0


if __name__ == "__main__":
    sys.exit(main())
