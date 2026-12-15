"""The pass rule of the live check for T-301 (``plugin/proof/stop-turn-check.py``). Hermes-free: the live check
itself starts a real, billed bot turn, so only its verdict is tested here."""

from __future__ import annotations

import importlib.util
from pathlib import Path

CHECK = Path(__file__).resolve().parents[2] / "proof" / "stop-turn-check.py"
_spec = importlib.util.spec_from_file_location("stop_turn_check", CHECK)
check = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(check)

STOPPING = {"result": "stopping"}
FINISHED = {"result": "already_finished"}


def test_a_stop_that_worked_passes():
    assert check.verdict(200, STOPPING, 1.2, 200, FINISHED, 0) == "PASS"


def test_a_stop_that_was_acknowledged_while_the_turn_still_spoke_fails():
    """Codex review of #37: we claimed the turn was stopped and its reply still completed."""
    assert check.verdict(200, STOPPING, 1.2, 200, FINISHED, 1) == "FAIL"


def test_a_turn_that_had_already_finished_proves_nothing_whatever_it_said():
    """The first stop answered ``already_finished``: the reply had gone out before the stop, as the contract
    allows, so the stop was never tested. Not a PASS, and not a FAIL either."""
    assert check.verdict(200, FINISHED, 0.1, 200, FINISHED, 0) == "INCONCLUSIVE"
    assert check.verdict(200, FINISHED, 0.1, 200, FINISHED, 3) == "INCONCLUSIVE"


def test_an_error_answer_fails_whatever_was_said():
    for code, body in ((404, {"error": "unknown_turn"}), (503, {"error": "stop_unavailable"}), (500, {})):
        for after in (0, 2):
            assert check.verdict(code, body, 1.2, 200, FINISHED, after) == "FAIL", (code, after)


def test_each_other_part_of_the_rule_still_fails_it():
    assert check.verdict(200, STOPPING, None, 200, FINISHED, 0) == "FAIL"  # the turn never completed
    assert check.verdict(200, STOPPING, 61.0, 200, FINISHED, 0) == "FAIL"  # too slowly
    assert check.verdict(200, STOPPING, 1.2, 200, STOPPING, 0) == "FAIL"  # the second stop still signalled


def test_the_exit_codes_tell_the_three_apart():
    assert [check.EXIT[v] for v in ("PASS", "FAIL", "INCONCLUSIVE")] == [0, 1, 3]  # 2 stays the usage error
