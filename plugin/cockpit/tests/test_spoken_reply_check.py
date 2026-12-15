"""The live check for T-297 (``plugin/proof/spoken-reply-check.py``) tells a plain spoken reply, of any length (T-360), from a written one.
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
])
def test_a_written_reply_fails(tmp_path, text):
    code, out = _check(tmp_path, text)
    assert code == 1 and "FAIL" in out


PLAIN_120 = " ".join(
    ["I think the question of what a good life is has been with people for as long as they have been talking."] * 6)


def test_a_120_word_plain_spoken_reply_passes(tmp_path):
    assert len(PLAIN_120.split()) >= 120
    code, out = _check(tmp_path, PLAIN_120)
    assert code == 0 and "PASS" in out


def test_a_long_plain_reply_in_several_paragraphs_passes(tmp_path):
    paragraph = " ".join(["Here is one more thing to think about, said plainly and without any list."] * 8)
    code, out = _check(tmp_path, "\n\n".join([paragraph] * 5))
    assert code == 0 and "PASS" in out


@pytest.mark.parametrize("marked", [
    "- Plan your day\n- Write code",
    "# Plan",
    "I can **plan** your day.",
    "See [the notes](https://example.com/n).",
    "Use `ls` to list files.",
])
def test_a_long_reply_with_a_list_or_markdown_still_fails(tmp_path, marked):
    code, out = _check(tmp_path, PLAIN_120 + "\n\n" + marked)
    assert code == 1 and "FAIL" in out


def test_the_check_takes_no_length_limit(tmp_path):
    """A second argument was the word limit; there is none now, and an old call must not pass quietly with it ignored."""
    stream = tmp_path / "stream.sse"
    event = {"type": "message.completed", "data": {"role": "assistant", "text": PLAIN_120}}
    stream.write_text(f"data: {json.dumps(event)}\n\n")
    done = subprocess.run([sys.executable, str(CHECK), str(stream), "60"], capture_output=True, text=True)
    assert done.returncode == 2 and "limit" in done.stdout.lower() and "PASS" not in done.stdout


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


def _stream(tmp_path, *messages):
    """A stream of completed assistant messages, each (message_id, text)."""
    stream = tmp_path / "stream.sse"
    lines = [f"data: {json.dumps({'type': 'message.completed', 'data': {'role': 'assistant', 'message_id': mid, 'text': text}})}\n\n"
             for mid, text in messages]
    stream.write_text("".join(lines))
    done = subprocess.run([sys.executable, str(CHECK), str(stream)], capture_output=True, text=True)
    return done.returncode, done.stdout


def test_markdown_in_an_earlier_message_of_a_multi_message_reply_fails(tmp_path):
    """The reply to one turn can be several messages (an intro, then the answer): each is checked, not only the last."""
    code, out = _stream(tmp_path, ("m_1", "# Plan\nOne moment."), ("m_2", PLAIN_120))
    assert code == 1 and "FAIL" in out and "heading" in out


def test_several_plain_messages_pass_and_are_counted(tmp_path):
    code, out = _stream(tmp_path, ("m_1", "One moment, let me think."), ("m_2", PLAIN_120))
    assert code == 0 and "PASS" in out and "messages=2" in out


def test_a_later_completion_of_the_same_message_replaces_the_earlier_copy(tmp_path):
    code, out = _stream(tmp_path, ("m_1", "- a list"), ("m_1", "A plain, corrected message."))
    assert code == 0 and "messages=1" in out
    code, out = _stream(tmp_path, ("m_1", "A plain message."), ("m_1", "- now a list"))
    assert code == 1
