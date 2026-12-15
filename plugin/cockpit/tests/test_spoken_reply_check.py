"""The live check for T-297 (``plugin/proof/spoken-reply-check.py``) tells a short plain reply from a written one.
Hermes-free: it reads a recorded event stream, and prints counts, never the reply."""

from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path

import pytest

CHECK = Path(__file__).resolve().parents[2] / "proof" / "spoken-reply-check.py"


def _check(tmp_path, text, *args):
    stream = tmp_path / "stream.sse"
    event = {"type": "message.completed", "data": {"role": "assistant", "text": text}}
    stream.write_text(f"event: message.completed\ndata: {json.dumps(event)}\n\n")
    done = subprocess.run([sys.executable, str(CHECK), str(stream), *args], capture_output=True, text=True)
    return done.returncode, done.stdout


@pytest.mark.parametrize("text", [
    "I can help with your day. Ask me anything.",
    "Sure, I keep your calendar and notes. Want the day's plan?",
])
def test_a_short_plain_reply_passes(tmp_path, text):
    code, out = _check(tmp_path, text)
    assert code == 0 and "PASS" in out


@pytest.mark.parametrize("text", [
    "Here is what I can do:\n\n- Plan your day\n- Write code",
    "# Plan\nI can help.",
    "Use `ls` to list files.",
    "I can **plan** your day.",
    "I can *plan* your day.",
    "I can _plan_ your day.",
    "See [the notes](https://example.com/n).",
    "One. Two. Three. Four.",
    "word " * 61,
])
def test_a_written_reply_fails(tmp_path, text):
    code, out = _check(tmp_path, text)
    assert code == 1 and "FAIL" in out


@pytest.mark.parametrize("text", [
    "Sure, my_var_name is fine. Two times three is 2 * 3.",
    "That costs 5*3 or 7 * 8 dollars.",
])
def test_plain_asterisks_and_underscores_that_are_not_emphasis_pass(tmp_path, text):
    code, out = _check(tmp_path, text)
    assert code == 0 and "PASS" in out


@pytest.mark.parametrize("line", [
    "data: {not json",
    "data: [1, 2]",
    'data: {"type": "message.completed", "data": "oops"}',
])
def test_a_malformed_stream_line_is_inconclusive_not_a_fail(tmp_path, line):
    stream = tmp_path / "stream.sse"
    stream.write_text(line + "\n\n")
    done = subprocess.run([sys.executable, str(CHECK), str(stream)], capture_output=True, text=True)
    assert done.returncode == 2 and "FAIL" not in done.stdout
    assert "inconclusive" in done.stdout


def test_a_good_reply_after_a_malformed_line_is_still_inconclusive(tmp_path):
    """One unreadable line means the stream was not read whole; the reply found may not be the last."""
    stream = tmp_path / "stream.sse"
    event = {"type": "message.completed", "data": {"role": "assistant", "text": "Short and plain."}}
    stream.write_text(f"data: {{broken\n\ndata: {json.dumps(event)}\n\n")
    done = subprocess.run([sys.executable, str(CHECK), str(stream)], capture_output=True, text=True)
    assert done.returncode == 2 and "PASS" not in done.stdout


def test_the_reply_is_never_printed(tmp_path):
    _, out = _check(tmp_path, "My secret passport number is ABC123.")
    assert "passport" not in out and "ABC123" not in out


def test_no_reply_is_inconclusive_not_a_pass(tmp_path):
    stream = tmp_path / "stream.sse"
    stream.write_text("event: status\ndata: {\"type\": \"status\", \"data\": {}}\n\n")
    done = subprocess.run([sys.executable, str(CHECK), str(stream)], capture_output=True, text=True)
    assert done.returncode == 2
