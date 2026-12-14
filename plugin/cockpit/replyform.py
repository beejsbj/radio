"""Which of a bot's messages answer a voice message (T-224).

A voice message is answered in voice, a typed one in text. The plugin knows this and the phone
doesn't: a reply can reach the phone as a push with the app closed, and then the phone has only the
reply to go on. So the plugin marks a reply ``voice_reply`` (on the stream, in history and in the
push) when the turn it belongs to started from a voice message.

The adapter notes each message's kind just before it hands the message to the gateway (a turn can
start before the gateway's ``handle_message`` returns), and forgets it if the gateway refuses it. It asks again when
the gateway starts that message's turn. The two are not the same moment: a message that arrives
while the bot is busy waits, and its turn starts later, in the order the gateway queued them. A
call's turns (``voice_turn``) are not marked: the call speaks its own replies, and a second voice
would double them.

No Hermes Agent imports, so the contract tests can run without a Hermes Agent checkout.
"""

from __future__ import annotations

from collections import OrderedDict
from typing import Optional

from . import contract


class ReplyForms:
    def __init__(self, remember: int = 500):
        self._kinds: "OrderedDict[str, str]" = OrderedDict()
        self._remember = remember
        self._turn_kind: dict[str, Optional[str]] = {}

    def note(self, client_message_id: str, kind: str) -> None:
        """The gateway took a message of ``kind`` from Radio under this id."""
        self._kinds[client_message_id] = kind
        self._kinds.move_to_end(client_message_id)
        while len(self._kinds) > self._remember:
            self._kinds.popitem(last=False)

    def forget(self, client_message_id: str) -> None:
        """The gateway did not take the message after all: whatever was noted for it goes."""
        self._kinds.pop(client_message_id, None)

    def start(self, bot_id: str, client_message_id: Optional[str]) -> None:
        """The gateway started a turn for that message. A message this plugin never noted (or has
        forgotten) is answered as text, which is always safe: nothing plays by itself."""
        kind = self._kinds.get(client_message_id) if client_message_id else None
        self._turn_kind[bot_id] = contract.VOICE_REPLY if kind == contract.VOICE_MESSAGE else None

    def end(self, bot_id: str) -> None:
        self._turn_kind.pop(bot_id, None)

    def reply_kind(self, bot_id: str) -> Optional[str]:
        """``voice_reply`` for a reply to a voice message, or None for any other reply."""
        return self._turn_kind.get(bot_id)
