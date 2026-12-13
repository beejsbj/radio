"""Red-first check for the plugin tests: break one behaviour at a time, run the tests, put it back.

    python3 plugin/proof/mutation-check.py        # from the repository root, on bjslab via the queue

Each mutation names the tests that must go red. The check passes when every mutation turns its
named tests red and the untouched suite is green before and after. Files are restored even when a
run fails.
"""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PKG = ROOT / "plugin" / "cockpit"

MUTATIONS = [
    {
        "name": "the adapter stops checking that a bot is routed",
        "file": PKG / "adapter.py",
        "old": 'if (source.profile or None) != expected or getattr(source, "profile_route_rejected", False):',
        "new": "if False:",
        "must_fail": ["test_a_bot_without_a_route_is_refused_before_it_reaches_the_gateway"],
    },
    {
        "name": "the stream stops carrying the appended delta",
        "file": PKG / "adapter.py",
        "old": '"delta": contract.appended_suffix(previous, text),',
        "new": '"delta": None,',
        "must_fail": ["test_a_streamed_reply_grows_in_place_on_the_bot_stream"],
    },
    {
        "name": "the key store stops rereading its file after a revocation",
        "file": PKG / "keys.py",
        "old": "if stamp != self._stamp:",
        "new": "if self._stamp is None:",
        "must_fail": ["test_revoked_key_is_refused_by_a_store_that_already_loaded_it"],
    },
]


def run_tests() -> tuple[int, str]:
    proc = subprocess.run(["plugin/test.sh", "-rA"], cwd=ROOT, capture_output=True, text=True)
    return proc.returncode, proc.stdout + proc.stderr


def failed_tests(output: str) -> set[str]:
    return set(re.findall(r"^(?:FAILED|ERROR) \S+::(\w+)", output, re.M))


def summary(output: str) -> str:
    lines = [l for l in output.splitlines() if re.search(r"\d+ (passed|failed)", l)]
    return lines[-1].strip("= ") if lines else "(no summary)"


def main() -> int:
    ok = True
    code, out = run_tests()
    print(f"baseline: exit {code}: {summary(out)}")
    ok &= code == 0
    for m in MUTATIONS:
        original = m["file"].read_text()
        assert original.count(m["old"]) == 1, f"mutation target not unique: {m['name']}"
        try:
            m["file"].write_text(original.replace(m["old"], m["new"]))
            code, out = run_tests()
        finally:
            m["file"].write_text(original)
        failed = failed_tests(out)
        hit = all(t in failed for t in m["must_fail"])
        ok &= hit and code != 0
        print(f"mutation: {m['name']}: exit {code}: {summary(out)}")
        print(f"  failed: {', '.join(sorted(failed)) or 'none'}")
        print(f"  expected red: {', '.join(m['must_fail'])}: {'yes' if hit else 'NO'}")
    code, out = run_tests()
    print(f"restored: exit {code}: {summary(out)}")
    ok &= code == 0
    print("mutation check:", "passed" if ok else "FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
