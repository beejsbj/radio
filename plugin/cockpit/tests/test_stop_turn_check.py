"""The pass rule of the live check for T-301 (``plugin/proof/stop-turn-check.py``). Hermes-free: the live check
itself starts a real, billed bot turn, so only what it measures and its verdict are tested here.

The check asks whether the bot *stopped generating*, not whether a message was delivered: on a working stop the
plugin's ``on_processing_complete`` completes the turn's open message, holding the partial reply."""

from __future__ import annotations

import importlib.util
from pathlib import Path

import pytest

CHECK = Path(__file__).resolve().parents[2] / "proof" / "stop-turn-check.py"
_spec = importlib.util.spec_from_file_location("stop_turn_check", CHECK)
check = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(check)

STOPPING = {"result": "stopping"}
FINISHED = {"result": "already_finished"}
N = check.LINES


def _numbered(n):
    return "\n".join(f"{i}. number {i}, a short sentence." for i in range(1, n + 1))


def _stream(*events):
    """(seconds after the stop answer, type, text) -> the (time, event) pairs the check records, stop answered at t=100."""
    return [(100.0 + after, {"type": kind, "data": {"turn_id": "t_a", "role": "assistant", "text": text}})
            for after, kind, text in events]


def test_the_prompt_asks_for_as_many_lines_as_the_rule_counts():
    assert f"1 to {N}" in check.PROMPT


def test_numbered_lines_are_counted_never_returned():
    assert check.numbered_lines(_numbered(7)) == 7
    assert check.numbered_lines("I stopped here.\nGlad to help.") == 0
    assert check.numbered_lines("") == 0


def test_a_working_stop_that_still_completes_its_partial_reply_passes():
    """Opus on fa400fd: the plugin completes the turn's open message when the turn ends, so a message.completed with
    the partial text after a good stop is normal, not a failure."""
    events = _stream((-1.0, "message.delta", _numbered(20)), (0.4, "message.delta", _numbered(24)),
                     (0.9, "message.completed", _numbered(24)))
    late, numbered = check.measure(events, "t_a", answered_at=100.0)
    assert late == pytest.approx(0.4) and numbered == 24
    assert check.verdict(200, STOPPING, 1.2, 200, FINISHED, late, numbered) == "PASS"


def test_text_that_keeps_arriving_long_after_the_stop_fails():
    events = _stream((0.5, "message.delta", _numbered(30)), (8.0, "message.delta", _numbered(45)))
    late, numbered = check.measure(events, "t_a", answered_at=100.0)
    assert late == pytest.approx(8.0)
    assert check.verdict(200, STOPPING, 9.0, 200, FINISHED, late, numbered) == "FAIL"


def test_text_up_to_five_seconds_after_the_stop_is_still_a_pass():
    assert check.verdict(200, STOPPING, 6.0, 200, FINISHED, 5.0, 30) == "PASS"
    assert check.verdict(200, STOPPING, 6.1, 200, FINISHED, 5.1, 30) == "FAIL"


def test_a_reply_that_reached_half_the_lines_fails_however_fast_the_text_stopped():
    events = _stream((0.2, "message.completed", _numbered(N // 2)))
    late, numbered = check.measure(events, "t_a", answered_at=100.0)
    assert numbered == N // 2
    assert check.verdict(200, STOPPING, 1.0, 200, FINISHED, late, numbered) == "FAIL"
    assert check.verdict(200, STOPPING, 1.0, 200, FINISHED, 0.0, N // 2 - 1) == "PASS"


def test_only_this_turns_own_assistant_text_is_measured():
    other = [(105.0, {"type": "message.delta", "data": {"turn_id": "t_b", "role": "assistant", "text": _numbered(90)}}),
             (105.0, {"type": "message.delta", "data": {"turn_id": "t_a", "role": "user", "text": _numbered(90)}}),
             (105.0, {"type": "turn.completed", "data": {"turn_id": "t_a"}})]
    assert check.measure(other, "t_a", answered_at=100.0) == (0.0, 0)


def test_a_turn_that_had_already_finished_proves_nothing_whatever_it_said():
    assert check.verdict(200, FINISHED, 0.1, 200, FINISHED, 0.0, N) == "INCONCLUSIVE"
    assert check.verdict(200, FINISHED, 0.1, 200, FINISHED, 9.0, 0) == "INCONCLUSIVE"


def test_an_error_answer_fails_whatever_was_said():
    for code, body in ((404, {"error": "unknown_turn"}), (503, {"error": "stop_unavailable"}), (500, {})):
        assert check.verdict(code, body, 1.2, 200, FINISHED, 0.0, 10) == "FAIL", code


def test_each_other_part_of_the_rule_still_fails_it():
    assert check.verdict(200, STOPPING, None, 200, FINISHED, 0.0, 10) == "FAIL"  # the turn never completed
    assert check.verdict(200, STOPPING, 61.0, 200, FINISHED, 0.0, 10) == "FAIL"  # too slowly
    assert check.verdict(200, STOPPING, 1.2, 200, STOPPING, 0.0, 10) == "FAIL"  # the second stop still signalled


def test_the_exit_codes_tell_the_three_apart():
    assert [check.EXIT[v] for v in ("PASS", "FAIL", "INCONCLUSIVE")] == [0, 1, 3]  # 2 stays the usage error
