"""The short spoken style every bot answers a call in (T-297).

A voice turn (one of Burooj's turns in a call) and a voice message are answered as a phone call would
be: one to three short sentences, no lists, headings, markdown or code. The adapter sets this note as
the event's ``channel_prompt``, Hermes Agent's own per-turn ephemeral system prompt ("applied at API
call time, never written to the transcript; it is stored with the session, see docs/dev.md), so the instruction travels with the turn and depends on
no bot's profile: a bot added later gets it too. A typed message carries none.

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


def channel_prompt_for(kind: str) -> Optional[str]:
    """The note for a spoken kind; None for typed text, which keeps the bot's own written style."""
    return SPOKEN_STYLE_NOTE if kind in contract.SPOKEN_KINDS else None
