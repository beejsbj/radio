"""Checks summarise.py on synthetic logs, without a phone.

    python3 -I app/proof/turn-latency/test_summarise.py

The proof log holds two calls (the latency set, then the command phrases), and each call's clock
starts at 0, so a spotter hit must be set only against pauses and speech from its own call.
"""
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def vf(line):
    return f"12-13 08:00:35.175 I/RadioVoiceFront(29052): {line}"


def call(directory, lines):
    return "\n".join([
        f"== 2026-12-13T13:00:25Z  call with proof audio files/{directory} (hands-free, dry run: nothing is sent to a bot)",
        f"== 2026-12-13T13:02:35Z  PROOF: {directory}",
        "== 2026-12-13T13:02:36Z  turn ends, turn-model verdicts and keyword hits",
        *[vf(line) for line in lines],
    ])


def summarise(log):
    with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
        f.write(log + "\n")
    try:
        return subprocess.run([sys.executable, "-I", os.path.join(HERE, "summarise.py"), f.name],
                              capture_output=True, text=True, check=True).stdout
    finally:
        os.unlink(f.name)


def hit_rows(out):
    return [line for line in out.splitlines() if line.startswith("| ") and " at " in line and "atMs" not in line]


class SpotterHits(unittest.TestCase):
    def test_each_hit_is_timed_against_its_own_call(self):
        # Latency call: stretch ends 3000, Burooj starts again 3500, the hit lands 3650 (650 ms late,
        # 150 ms into the next stretch). Keywords call: its clock also starts at 0; a pause at 3500
        # there must not be read as the end of the latency call's stretch.
        log = "\n".join([
            call("turnproof_latency", ["speech started atMs=1000", "pause atMs=3000",
                                       "speech started atMs=3500", "keyword SendNow atMs=3650"]),
            call("turnproof_keywords", ["speech started atMs=1200", "pause atMs=3500",
                                        "keyword HoldOn atMs=4150"]),
        ])
        rows = hit_rows(summarise(log))
        self.assertEqual(rows, [
            "| turnproof_latency | SendNow at 3650 | the one before | 650 | 150 |",
            "| turnproof_keywords | HoldOn at 4150 | the one before | 650 | - |",
        ])

    def test_a_hit_before_its_own_stretch_ends_is_timed_against_that_stretch(self):
        # 1000 ms into the second stretch, still speaking: the engine counts it for that stretch
        # (600 ms or more in), so it is timed against that stretch's end at 4300, not the pause at
        # 2500 before it (Hydrogen's delta check).
        rows = hit_rows(summarise(call("turnproof_keywords", [
            "speech started atMs=1000", "pause atMs=2500", "speech started atMs=3000",
            "keyword HoldOn atMs=4000", "pause atMs=4300"])))
        self.assertEqual(rows, ["| turnproof_keywords | HoldOn at 4000 | being said | -300 | - |"])

    def test_a_hit_logged_without_its_name_still_counts(self):
        # Release builds log the hit's time only (no command name).
        rows = hit_rows(summarise(call("turnproof_keywords", ["pause atMs=2000", "keyword atMs=2700"])))
        self.assertEqual(rows, ["| turnproof_keywords | hit at 2700 | the one before | 700 | - |"])


class MissingCallHeader(unittest.TestCase):
    # T-241 (Sonnet's delta check of PR #12, finding 5): a log cut by hand, or from an older recipe,
    # has hits but no `call with proof audio files/` header. It used to print nothing about them.
    HITS_WITHOUT_HEADER = "\n".join([
        "== 2026-12-13T13:02:36Z  turn ends, turn-model verdicts and keyword hits",
        vf("speech started atMs=1000"), vf("pause atMs=3000"), vf("keyword SendNow atMs=3650"),
    ])

    def test_hits_without_a_call_header_say_so(self):
        out = summarise(self.HITS_WITHOUT_HEADER)
        self.assertIn("WARNING", out)
        self.assertIn("1 spotter hit", out)
        self.assertEqual(hit_rows(out), [])

    def test_a_log_without_hits_says_nothing_about_them(self):
        self.assertNotIn("WARNING", summarise(call("turnproof_keywords", ["pause atMs=2000"])))

    def test_a_log_with_its_header_has_no_warning(self):
        out = summarise(call("turnproof_keywords", ["pause atMs=2000", "keyword atMs=2700"]))
        self.assertNotIn("WARNING", out)


if __name__ == "__main__":
    unittest.main()
