"""Switch-off check for the call engine's timelines (T-211): break one rule at a time, run the
timeline tests, put it back.

    python3 app/proof/call-switch-off-check.py   # from the repository root; on bjslab inside
                                                 # cockpit resources run --profile local-small

Each break names the timelines that must go red. The check passes when every break turns its named
timelines red and the untouched suite is green before and after. Files are restored even when a run
fails. The second break is the mutation from Sonnet's review of PR #5 (finding 5), which the suite
used to survive.
"""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ENGINE = ROOT / "app" / "call" / "src" / "main" / "kotlin" / "dev" / "burooj" / "cockpitradio" / "call" / "CallEngine.kt"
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
]


def run_tests() -> tuple[int, set[str], str]:
    proc = subprocess.run(["app/build.sh", ":call:test", "--rerun-tasks"], cwd=ROOT, capture_output=True, text=True)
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
        original = ENGINE.read_text()
        assert original.count(b["old"]) == 1, f"break target not unique: {b['name']}"
        try:
            ENGINE.write_text(original.replace(b["old"], b["new"]))
            code, failed, summary = run_tests()
        finally:
            ENGINE.write_text(original)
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
