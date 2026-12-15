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
    assert check.verdict(200, STOPPING, 1.2, 200, FINISHED, 0)


def test_a_reply_of_the_stopped_turn_that_still_completed_fails_the_check():
    """Codex review of #37: the stop was acknowledged and the turn ended, but the turn's reply was still
    delivered, so the stop did not do what the check proves."""
    assert not check.verdict(200, STOPPING, 1.2, 200, FINISHED, 1)


def test_each_other_part_of_the_rule_still_fails_it():
    assert not check.verdict(200, FINISHED, 1.2, 200, FINISHED, 0)  # the first stop was not "stopping"
    assert not check.verdict(200, STOPPING, None, 200, FINISHED, 0)  # the turn never completed
    assert not check.verdict(200, STOPPING, 61.0, 200, FINISHED, 0)  # too slowly
    assert not check.verdict(200, STOPPING, 1.2, 200, STOPPING, 0)  # the second stop still signalled
    assert not check.verdict(503, {"error": "stop_unavailable"}, 1.2, 200, FINISHED, 0)
