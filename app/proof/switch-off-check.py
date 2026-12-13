"""Switch-off check for the app tests: break one behaviour at a time, run the unit tests, put it back.

    python3 app/proof/switch-off-check.py        # from the repository root; on bjslab inside
                                                 # cockpit resources run --profile local-small

Each break names the tests that must go red. The check passes when every break turns its named tests
red and the untouched suite is green before and after. Files are restored even when a run fails.
"""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAIN = ROOT / "app" / "app" / "src" / "main" / "java" / "dev" / "burooj" / "cockpitradio"
RESULTS = ROOT / "app" / "app" / "build" / "test-results" / "testDebugUnitTest"

BREAKS = [
    {
        "name": "the codec stops mapping message.delta (a growing reply)",
        "file": MAIN / "backend" / "ContractCodec.kt",
        "old": '"message.delta" -> ConversationEvent.BotText(',
        "new": '"message.delta.off" -> ConversationEvent.BotText(',
        "must_fail": [
            "reads the recorded stream into conversation events",
            "a streamed reply grows in place, in one message, then completes",
            "a reply captured from Hermes Agent grows in place across its partials",
            "a captured reply grows in one bubble on screen, then completes",
        ],
    },
    {
        "name": "the reducer adds a new bubble for every partial instead of updating it in place",
        "file": MAIN / "conversation" / "Transcript.kt",
        "old": "return if (index < 0) copy(messages = messages + message)",
        "new": "return if (true) copy(messages = messages + message)",
        "must_fail": [
            "a streamed reply grows in place, in one message, then completes",
            "a reply captured from Hermes Agent grows in place across its partials",
            "a captured reply grows in one bubble on screen, then completes",
        ],
    },
]


def run_tests() -> tuple[int, set[str], str]:
    proc = subprocess.run(["app/build.sh", "testDebugUnitTest"], cwd=ROOT, capture_output=True, text=True)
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
        original = b["file"].read_text()
        assert original.count(b["old"]) == 1, f"break target not unique: {b['name']}"
        try:
            b["file"].write_text(original.replace(b["old"], b["new"]))
            code, failed, summary = run_tests()
        finally:
            b["file"].write_text(original)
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
