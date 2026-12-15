"""The spoken style note keeps the spoken form and has no length cap (T-360).

Burooj: "I don't want artificial limits on length. What if I start a long philosophical convo with Rose?"
So the note says what a spoken reply sounds like (plain words, no lists, headings, markdown, links, code or
emoji, conversational) and asks the bot to match the length to the conversation: brief for a quick ask,
longer when he goes deep or asks for more. Hermes-free: it reads the note itself."""

from __future__ import annotations

import re

import pytest

from cockpit import contract
from cockpit.spoken_style import SPOKEN_STYLE_NOTE, channel_prompt_for

NUMBER = r"(?:\d+|one|two|three|four|five|six|seven|eight|nine|ten|a few|a couple of|several)"
UNIT = r"(?:sentences?|words?|lines?|paragraphs?|minutes?|seconds?)"


def caps_length(note):
    """What fixes a length in a note: a count of sentences, words, lines, paragraphs or time, or a limit on them."""
    note = note.lower()
    return bool(re.search(rf"\b{NUMBER}\b[\w\s-]{{0,24}}\b{UNIT}\b", note)
                or re.search(rf"\b(?:at most|no more than|up to|under|fewer than|maximum|limit)\b[\w\s-]{{0,16}}\b{UNIT}\b", note)
                or "one to three" in note or "short sentences" in note)


def test_the_note_has_no_sentence_word_or_time_cap():
    assert not caps_length(SPOKEN_STYLE_NOTE), "a length cap is back in the note"
    assert caps_length("Answer in one to three short sentences.") and caps_length("Keep it to 60 words.")


@pytest.mark.parametrize("kind", contract.SPOKEN_KINDS)
@pytest.mark.parametrize("length", [None, contract.REPLY_LONG, contract.REPLY_SHORT])
def test_the_note_offers_to_post_in_the_chat_what_is_better_read_than_heard(kind, length):
    """Not tied to length: a recipe, steps, a command, a link or code is summed up aloud, then offered as text."""
    note = channel_prompt_for(kind, length).lower()
    assert "better read than heard" in note
    for thing in ("recipe", "steps", "command", "link", "code"):
        assert thing in note
    assert "gist" in note and "offer to post it in the chat" in note


@pytest.mark.parametrize("form", ["plain", "conversational", "no lists", "headings", "markdown", "links", "code", "emoji", "spoken aloud"])
def test_the_note_keeps_every_form_rule(form):
    assert form in SPOKEN_STYLE_NOTE


def test_the_note_asks_the_bot_to_match_the_length_to_the_conversation():
    note = SPOKEN_STYLE_NOTE.lower()
    assert "length" in note and "conversation" in note
    assert "brief" in note and ("deep" in note or "more" in note)


def test_the_note_still_leads_with_the_answer_and_says_what_it_is_doing_first():
    note = SPOKEN_STYLE_NOTE.lower()
    assert "lead with the answer" in note
    assert "task that takes a while" in note


def test_the_note_names_nobody():
    assert "hermes" not in SPOKEN_STYLE_NOTE.lower()
    assert len(SPOKEN_STYLE_NOTE.split()) < 100


@pytest.mark.parametrize("kind", contract.SPOKEN_KINDS)
def test_a_spoken_kind_gets_the_note(kind):
    assert channel_prompt_for(kind) == SPOKEN_STYLE_NOTE


def test_typed_text_gets_none():
    assert channel_prompt_for(contract.DEFAULT_MESSAGE_KIND) is None
