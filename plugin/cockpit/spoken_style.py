"""The spoken style every bot answers a call in (T-297, T-360).

A voice turn (one of Burooj's turns in a call) and a voice message are answered as a phone call would
be: plain conversational words, no lists, headings, markdown, links, code or emoji. By default (T-360), the bot matches it to the conversation, brief for a quick ask and longer when Burooj goes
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

# All spoken lengths share the form, text offer and progress cue. Only the length instruction changes.
_SPOKEN_FORM = (
    "This turn is spoken aloud. Answer the way you would on a phone call: plain, conversational "
    "words, no lists, headings, markdown, links, code or emoji. Lead with the answer. "
)
_SPOKEN_FOLLOW_UP = (
    " When something is better read than heard (a recipe, steps, a command, a link, code), "
    "say the gist and offer to post it in the chat. When you start a task that takes a while, "
    "say briefly what you are doing first."
)
SPOKEN_STYLE_NOTE = _SPOKEN_FORM + (
    "Match the length to the conversation: brief for a quick question, longer when the listener "
    "goes deep or asks for more."
) + _SPOKEN_FOLLOW_UP

# T-311. Only this turn's length changes. The text offer still applies to material better read.
LONG_SCOPE = (
    "Give the full explanation in order, in as many spoken sentences as it takes. Say when you have finished. "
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
