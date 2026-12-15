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


# Long and Short share the form, text offer and progress cue. Only the middle sentence changes.
_SPOKEN_FORM = (
    "This turn is spoken aloud. Answer the way you would on a phone call: plain, conversational "
    "words, no lists, headings, markdown, links, code or emoji. Lead with the answer. "
)
_SPOKEN_FOLLOW_UP = (
    " When something is better read than heard (a recipe, steps, a command, a link, code), "
    "say the gist and offer to post it in the chat. When you start a task that takes a while, "
    "say briefly what you are doing first."
)
# T-311. Only this turn's length changes. The text offer still applies to material better read.
LONG_SCOPE = (
    "Give the full explanation in order, in as many spoken sentences as it takes. "
    "The listener's own words come first: if they ask for it short, follow them."
)
LONG_SPOKEN_NOTE = _SPOKEN_FORM + LONG_SCOPE + _SPOKEN_FOLLOW_UP
SHORT_SPOKEN_NOTE = _SPOKEN_FORM + "Answer in one sentence." + _SPOKEN_FOLLOW_UP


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
