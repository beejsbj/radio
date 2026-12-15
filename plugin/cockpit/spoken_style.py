"""The spoken style every bot answers a call in (T-297, T-360).

A voice turn (one of Burooj's turns in a call) and a voice message are answered as a phone call would
be: plain conversational words, no lists, headings, markdown, links, code or emoji. The length is not
fixed (T-360): the bot matches it to the conversation, brief for a quick ask and longer when Burooj goes
deep or asks for more, so a long talk with a bot is not cut short. Something better read than heard (a recipe, steps, a command,
a link, code) is summed up aloud and offered in the chat as text, whatever the length. The adapter sets this note as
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
    "This turn is spoken aloud. Answer the way you would on a phone call: plain, conversational "
    "words, no lists, headings, markdown, links, code or emoji. Lead with the answer. Match the "
    "length to the conversation: brief for a quick question, longer when the listener goes deep "
    "or asks for more. When something is better read than heard (a recipe, steps, a command, a "
    "link, code), say the gist and offer to post it in the chat. When you start a task that takes a while, say briefly what you are doing "
    "first."
)


def channel_prompt_for(kind: str) -> Optional[str]:
    """The note for a spoken kind; None for typed text, which keeps the bot's own written style."""
    return SPOKEN_STYLE_NOTE if kind in contract.SPOKEN_KINDS else None
