"""Switch-off check for the call engine's timelines (T-211, T-213): break one rule at a time, run
the timeline tests, put it back.

    python3 app/proof/call-switch-off-check.py   # from the repository root; on bjslab inside
                                                 # cockpit resources run --profile local-small

To build elsewhere, set CALL_CHECK_GRADLE to the command that runs Gradle tasks for this checkout,
for example on Burooj's Mac: CALL_CHECK_GRADLE="$HOME/.local/bin/radio-mac-gradle $PWD".

Each break names the timelines that must go red. The check passes when every break turns its named
timelines red and the untouched suite is green before and after. Files are restored even when a run
fails. The second break is the mutation from Sonnet's review of PR #5 (finding 5), which the suite
used to survive.
"""

from __future__ import annotations

import os
import re
import shlex
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ENGINE = ROOT / "app" / "call" / "src" / "main" / "kotlin" / "dev" / "burooj" / "cockpitradio" / "call" / "CallEngine.kt"
HANDS_FREE = ENGINE.with_name("HandsFreeTurns.kt")
RESULTS = ROOT / "app" / "call" / "build" / "test-results" / "test"

BREAKS = [
    {
        "name": "the engine never sends the voice turn (stub out SendVoiceTurn)",
        "old": "            CallAction.SendVoiceTurn(to, text, clientTurnId),\n",
        "new": "",
        "must_fail": [
            "one push-to-talk turn reaches Otto as a voice turn and his reply is spoken",
            "speech while the talk control is off never reaches Otto",
            "pressing talk while Otto speaks stops him and the next turn is sent",
        ],
    },
    {
        "name": "the engine accepts every segment (val inWindow = true; the review's mutation)",
        "old": "        val inWindow = event.startedAt >= opened - SEGMENT_HEAD_MS && (closed == null || event.startedAt < closed)\n",
        "new": "        val inWindow = true\n",
        "must_fail": ["speech while the talk control is off never reaches Otto"],
    },
    {
        "name": "a press while the last turn is being recognised reopens the window",
        "old": "        if (gateOpen || windowOpenedAt != null) return emptyList()\n",
        "new": "        if (gateOpen) return emptyList()\n",
        "must_fail": ["pressing talk while the last turn is still being recognised does not lose it"],
    },
    {
        "name": "a failed or cancelled turn ends silently instead of in NoAnswer",
        "old": '        if (run.outcome != "success" || reply.isNullOrBlank()) return noAnswer(client)\n',
        "new": '        if (run.outcome != "success" || reply.isNullOrBlank()) return emptyList()\n',
        "must_fail": [
            "a failed or cancelled turn says Otto did not answer, and the call carries on",
            "a turn whose send fails says Otto did not answer",
        ],
    },
    # T-213: hands-free turns. Each criterion's rule, each path to a command phrase, and the
    # review's fixes (PR #12).
    {
        "name": "T-213 criterion 1: every turn-model verdict counts as complete",
        "file": HANDS_FREE,
        "old": "        if (event.complete) completeAt = event.pausedAt\n",
        "new": "        completeAt = event.pausedAt\n",
        "must_fail": ["a mid-thought pause does not end the turn while the turn model says the speech is incomplete"],
    },
    {
        "name": "T-213 criterion 2, send now: the spotter's hit does nothing",
        "file": HANDS_FREE,
        "old": "        if (keyword != Keyword.SendNow && keyword != Keyword.HoldOn) return Step()\n",
        "new": "        if (keyword != Keyword.HoldOn) return Step()\n",
        "must_fail": [
            "send now ends the turn at once, even while the turn model says the speech is incomplete",
            "the spotter's send now ends the turn even when the transcript misses the phrase",
            "send now at the end of the transcript waits for the spotter, and is left out once it confirms",
        ],
    },
    {
        "name": "T-213 criterion 2, send now: said on its own, it is not a command",
        "file": HANDS_FREE,
        "old": "            SEND_NOW_ALONE.matches(text) -> Keyword.SendNow\n",
        "new": "",
        "must_fail": ["send now said on its own after a pause ends the turn without the spotter"],
    },
    {
        "name": "T-213 criterion 2, hold on: the spotter's hit does nothing",
        "file": HANDS_FREE,
        "old": "        if (keyword != Keyword.SendNow && keyword != Keyword.HoldOn) return Step()\n",
        "new": "        if (keyword != Keyword.SendNow) return Step()\n",
        "must_fail": [
            "hold on keeps the turn open past a pause until Burooj carries on",
            "the spotter's hold on keeps the turn open even when the transcript misses the phrase",
            "hold on at the end of the transcript holds the turn once the spotter confirms it",
        ],
    },
    {
        "name": "T-213 criterion 2, hold on: said on its own, it is not a command",
        "file": HANDS_FREE,
        "old": "            HOLD_ON_ALONE.matches(text) -> Keyword.HoldOn\n",
        "new": "",
        "must_fail": ["hold on said on its own after a pause holds the turn without the spotter"],
    },
    {
        "name": "T-213 criterion 3: the pause slider is ignored",
        "file": HANDS_FREE,
        "old": "            settings.endOfTurn == EndOfTurnMethod.Pause -> settings.pauseMs\n",
        "new": "",
        "must_fail": ["with the pause slider the turn ends once the pause reaches the set length"],
    },
    {
        "name": "T-213 review: a transcript that ends in a command phrase counts without the spotter",
        "file": HANDS_FREE,
        "old": "            trailing != null && trailing == spottedHere -> {\n",
        "new": "            trailing != null -> {\n",
        "must_fail": [
            "hold on at the end of what Burooj says stays in the turn when the spotter does not confirm it",
            "send now at the end of what Burooj says stays in the turn when the spotter does not confirm it",
        ],
    },
    {
        "name": "T-213 review: a late spotter hit reaches into the next turn",
        "file": HANDS_FREE,
        "old": "            speaking && at - stretchStartedAt >= MIN_PHRASE_MS -> spotted = keyword\n",
        "new": "            speaking -> spotted = keyword\n",
        "must_fail": [
            "a late send now from the last turn does not cut the next one short",
            "a late hold on from the last turn does not hold the next one",
        ],
    },
    {
        "name": "T-213 review: an interruption leaves a hands-free call listening",
        "old": "        if (!gateOpen) return emptyList()\n        if (settings.handsFree) {\n",
        "new": "        if (!gateOpen || settings.handsFree) return emptyList()\n        if (false) {\n",
        "must_fail": [
            "an interruption stops listening in a hands-free call, and what was heard still goes",
            "after an interruption the talk control starts listening again",
        ],
    },
    {
        "name": "T-213 re-review: a command from an earlier stretch still acts once Burooj carries on",
        "file": HANDS_FREE,
        "old": "        if (speaking) return\n        when (keyword) {\n",
        "new": "        when (keyword) {\n",
        "must_fail": [
            "a send now heard as Burooj carries on does not end the turn early",
            "a confirmed send now from the last stretch is left out but does not end the turn once Burooj carries on",
        ],
    },
    {
        "name": "T-213 delta check: a later stretch leaves the last one's phrase waiting for the spotter",
        "file": HANDS_FREE,
        "old": "        if (text.isNotEmpty()) unconfirmed = null\n",
        "new": "",
        "must_fail": [
            "a later stretch ends the wait for the spotter on the one before",
            "hold on said on its own does not take hold on off the stretch before it, transcript first",
        ],
    },
    {
        "name": "T-213 delta check: a hit is matched to the last stretch's phrase before it is placed by time",
        "file": HANDS_FREE,
        "old": (
            "            speaking && at - stretchStartedAt >= MIN_PHRASE_MS -> spotted = keyword\n"
            "            // The phrase the last stretch's transcript ended with: confirmed.\n"
            "            unconfirmed == keyword -> {\n"
            "                val stripped = strip(heard[unconfirmedIndex], keyword)\n"
            "                if (stripped.isEmpty()) heard.removeAt(unconfirmedIndex) else heard[unconfirmedIndex] = stripped\n"
            "                unconfirmed = null\n"
            "                act(keyword)\n"
            "            }\n"
        ),
        "new": (
            "            unconfirmed == keyword -> {\n"
            "                val stripped = strip(heard[unconfirmedIndex], keyword)\n"
            "                if (stripped.isEmpty()) heard.removeAt(unconfirmedIndex) else heard[unconfirmedIndex] = stripped\n"
            "                unconfirmed = null\n"
            "                act(keyword)\n"
            "            }\n"
            "            speaking && at - stretchStartedAt >= MIN_PHRASE_MS -> spotted = keyword\n"
        ),
        "must_fail": [
            "hold on said on its own does not take hold on off the stretch before it, spotter first",
            "a hit well into the next stretch is that stretch's, even while the last one's phrase waits",
        ],
    },
    {
        "name": "T-213 re-review: the talk control waits for the spotter",
        "file": HANDS_FREE,
        "old": "        // Burooj's own \"send now\": no phrase is left waiting for the spotter.\n        unconfirmed = null\n",
        "new": "",
        "must_fail": ["the talk control sends at once, even while a trailing phrase waits for the spotter"],
    },
]


def run_tests() -> tuple[int, set[str], str]:
    gradle = shlex.split(os.environ.get("CALL_CHECK_GRADLE", "app/build.sh"))
    proc = subprocess.run([*gradle, ":call:test", "--rerun-tasks"], cwd=ROOT, capture_output=True, text=True)
    out = proc.stdout + proc.stderr
    failed = set(re.findall(r"^\w+ > (.+) FAILED$", out, re.M))
    totals = re.findall(r"^(\d+ tests completed.*)$", out, re.M)
    passed = sum(len(re.findall(r"<testcase ", p.read_text())) for p in RESULTS.glob("TEST-*.xml"))
    summary = totals[-1] if totals else f"{passed} tests, all passed" if proc.returncode == 0 else "(no summary)"
    return proc.returncode, failed, summary


def main() -> int:
    ok = True
    code, failed, summary = run_tests()
    print(f"baseline: exit {code}: {summary}")
    ok &= code == 0
    for b in BREAKS:
        target = b.get("file", ENGINE)
        original = target.read_text()
        assert original.count(b["old"]) == 1, f"break target not unique: {b['name']}"
        try:
            target.write_text(original.replace(b["old"], b["new"]))
            code, failed, summary = run_tests()
        finally:
            target.write_text(original)
        hit = all(t in failed for t in b["must_fail"])
        ok &= hit and code != 0
        print(f"break: {b['name']}: exit {code}: {summary}")
        print(f"  failed: {'; '.join(sorted(failed)) or 'none'}")
        print(f"  expected red: {'yes' if hit else 'NO'}")
    code, failed, summary = run_tests()
    print(f"restored: exit {code}: {summary}")
    ok &= code == 0
    print("switch-off check:", "passed" if ok else "FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
