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
# The long note lifts only the usual style's limits on length: it never tells the bot to set aside anything the
# listener says, so brevity he asks for in his own words, in any phrasing, still holds (#44 round 7). A bot's profile
# may add its own short-style note after his words, as Otto's does (docs/dev.md, "Otto"); the long note names the
# kinds of limit so the bot can tell that note is the style, not his words. It assumes no sentence count for the usual
# style, which T-360 drops (#44 round 8).
LONG_SCOPE = (
    "The listener asked for depth on this turn, so any limit on length the usual style of a call sets, such as a "
    "count of sentences or offering the rest in text, doesn't apply to this answer: give the fuller answer asked "
    "for. The listener's own words come first: if they ask for it short, follow them."
)
LONG_SPOKEN_NOTE = (
    "This turn is spoken aloud, and the listener asked for the full explanation. Give all of it, in order, as "
    "spoken sentences: as many as it takes, in plain words, with no lists, headings, markdown, links, code or "
    "emoji. Lead with the answer in one sentence, then walk through the rest and say when you have finished. "
    + LONG_SCOPE + " When you start a task that takes a while, say briefly what you are doing first."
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
