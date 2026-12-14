"""T-224: which of a bot's messages answer a voice message. Pure bookkeeping, no Hermes Agent: the
adapter notes each message's kind as it hands it to the gateway, and reads it back when the gateway
starts that message's turn, which for a message that waited while the bot was busy is later."""

from __future__ import annotations

from cockpit import contract
from cockpit.replyform import ReplyForms


def test_a_turn_that_answers_a_voice_message_marks_its_replies_as_voice_replies():
    forms = ReplyForms()
    forms.note("v1", contract.VOICE_MESSAGE)
    forms.start("otto", "v1")
    assert forms.reply_kind("otto") == contract.VOICE_REPLY
    forms.end("otto")
    assert forms.reply_kind("otto") is None


def test_typed_text_and_a_calls_turn_are_answered_in_text():
    forms = ReplyForms()
    forms.note("c1", contract.DEFAULT_MESSAGE_KIND)
    forms.note("t1", "voice_turn")  # the call speaks its own replies; a second voice would double them
    for message_id in ("c1", "t1", "never-seen"):
        forms.start("otto", message_id)
        assert forms.reply_kind("otto") is None, message_id
        forms.end("otto")


def test_a_message_that_waited_while_the_bot_was_busy_is_answered_in_its_own_form():
    forms = ReplyForms()
    forms.note("c1", contract.DEFAULT_MESSAGE_KIND)
    forms.note("v1", contract.VOICE_MESSAGE)
    forms.note("c2", contract.DEFAULT_MESSAGE_KIND)
    answers = []
    for message_id in ("c1", "v1", "c2"):  # the gateway starts their turns in the order they were queued
        forms.start("otto", message_id)
        answers.append(forms.reply_kind("otto"))
        forms.end("otto")
    assert answers == [None, contract.VOICE_REPLY, None]


def test_each_bot_has_its_own_turn():
    forms = ReplyForms()
    forms.note("v1", contract.VOICE_MESSAGE)
    forms.note("c1", contract.DEFAULT_MESSAGE_KIND)
    forms.start("otto", "v1")
    forms.start("rose", "c1")
    assert (forms.reply_kind("otto"), forms.reply_kind("rose")) == (contract.VOICE_REPLY, None)


def test_it_forgets_old_messages_instead_of_growing_for_ever():
    forms = ReplyForms(remember=3)
    for n in range(10):
        forms.note(f"v{n}", contract.VOICE_MESSAGE)
    forms.start("otto", "v0")  # long forgotten: answered as text, never an error
    assert forms.reply_kind("otto") is None
    forms.start("otto", "v9")
    assert forms.reply_kind("otto") == contract.VOICE_REPLY


def test_a_forgotten_message_is_answered_as_text():
    forms = ReplyForms()
    forms.note("vm1", "voice_message")
    forms.forget("vm1")
    forms.start("otto", "vm1")
    assert forms.reply_kind("otto") is None
