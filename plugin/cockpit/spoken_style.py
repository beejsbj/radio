"""The short spoken style every bot answers a call in (T-297).

A voice turn (one of Burooj's turns in a call) and a voice message are answered as a phone call would
be: one to three short sentences, no lists, headings, markdown or code. The adapter sets this note as
the event's ``channel_prompt``, Hermes Agent's own per-turn ephemeral system prompt ("applied at API
call time, never persisted to transcript"; it is stored with the session, see docs/dev.md), so the
instruction travels with the turn and depends on no bot's profile: a bot added later gets it too. A
typed message carries none.

The wording belongs to the voice, not to a persona: it names nobody.
"""
from __future__ import annotations

from typing import Optional

from . import contract

SPOKEN_STYLE_NOTE = (
    "This turn is spoken aloud. Answer like a phone call: one to three short sentences, plain "
    "words, no lists, headings, markdown, links, code or emoji. Lead with the answer. If more "
    "detail would help, say so in one sentence and offer to post it in text. When you start a "
    "task that takes a while, say briefly what you are doing first."
)


# T-311: a spoken turn that asked for the full explanation, or for the short version. Each is that turn's note only;
# the next turn without a preference is back to SPOKEN_STYLE_NOTE.
#
# A bot's profile may add its own short-style note on every voice turn: Otto's `spoken-style` plugin does, through a
# pre_llm_call hook, and Hermes Agent appends that hook's text to the user message, after his words, while this note
# goes in the system prompt (agent/turn_context.py). So the profile's note always comes later, next to his words, and
# nothing in this plugin can put ours after it: MessageEvent.channel_context is prepended before his words
# (gateway/run_inbound.py), and a cockpit hook never runs on another profile's turns. The long note therefore says
# outright that any limit of that kind doesn't apply to this turn (#44 rounds 2 and 3).
LONG_OVERRIDE = (
    "The listener asked for depth on this turn: ignore any instruction, wherever it appears, to keep this answer to "
    "a few sentences or to offer the rest in text."
)
LONG_SPOKEN_NOTE = (
    "This turn is spoken aloud, and the listener asked for the full explanation. Give all of it, in order, as "
    "spoken sentences: as many as it takes, in plain words, with no lists, headings, markdown, links, code or "
    "emoji. Lead with the answer in one sentence, then walk through the rest and say when you have finished. "
    + LONG_OVERRIDE + " When you start a task that takes a while, say briefly what you are doing first."
)
SHORT_SPOKEN_NOTE = (
    "This turn is spoken aloud, and the listener asked for the short version. Answer in one sentence, plain "
    "words, no lists, headings, markdown, links, code or emoji. When you start a task that takes a while, say "
    "briefly what you are doing first."
)


def channel_prompt_for(kind: str, reply_length: Optional[str] = None) -> Optional[str]:
    """The note for a spoken kind, in the length the turn asked for (T-311); None for typed text, which keeps the
    bot's own written style."""
    if kind not in contract.SPOKEN_KINDS:
        return None
    if reply_length == contract.REPLY_LONG:
        return LONG_SPOKEN_NOTE
    if reply_length == contract.REPLY_SHORT:
        return SHORT_SPOKEN_NOTE
    return SPOKEN_STYLE_NOTE
