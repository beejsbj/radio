"""Radio never turns on Hermes Agent's ``/voice`` mode (T-260).

Hermes Agent's ``/voice`` command sets a per-chat mode in which the gateway speaks the bot's replies
itself, through its own text-to-speech provider (paid OpenAI speech, by default). Radio speaks
replies on the phone, in each bot's own voice (T-212), so a Radio conversation never needs it, and a
``/voice on`` typed in the composer would spend money for audio nobody hears. The gateway's
automatic-speech block (``CockpitAdapter._should_auto_tts_for_chat``) does not cover it: a chat's
explicit mode outranks that probe.

So the adapter answers the command itself and never hands it to the gateway: nothing is set, nothing
is saved, and the gateway's ``/voice`` handler never runs for a Radio chat. This module holds the
check and the answer; ``CockpitAdapter.send_text`` is the one place that calls it.
"""

from __future__ import annotations

import uuid
from typing import Any, Optional

from gateway.platforms.event import MessageEvent

from . import contract
from .attachments import Stored

NOTICE = ("Radio speaks replies on your phone, in each bot's own voice, so Hermes Agent's /voice "
          "mode stays off here. Nothing was changed, and this message wasn't sent to the bot.")


def is_voice_command(text: str) -> bool:
    """True when Hermes Agent would run ``text`` as its ``/voice`` command: the same parse it uses
    (leading attachment tags stripped, case folded, ``@bot`` suffix dropped) and its alias table."""
    name = MessageEvent(text=text).get_command()
    if not name:
        return False
    try:
        from hermes_cli.commands import resolve_command
        definition = resolve_command(name)
    except ImportError:  # no alias table to ask: the plain name is all there is
        definition = None
    return (definition.name if definition else name) == "voice"


async def decline(adapter: Any, bot_id: str, text: str, client_message_id: str, kind: str,
                  attachments: Optional[list[Stored]] = None) -> dict[str, Any]:
    """Take the message into the conversation as any message is (echoed, logged, a retry recognised)
    and answer it, without the gateway ever seeing it.

    Files sent with it are already saved by the server, so they are recorded in the echo: the retry
    then matches the original (202 ``duplicate``, not 409), and the files are referenced, so the usual
    retention removes them. The answer is published outside any turn and completed at once: a bot that
    is busy keeps its own turn, and the notice is never part of it."""
    echo: dict[str, Any] = {
        "message_id": client_message_id,
        "client_message_id": client_message_id,
        "text": text,
        "kind": kind,
    }
    receipt = {"client_message_id": client_message_id, "message_id": client_message_id}
    if attachments:
        echo["attachments"] = receipt["attachments"] = [a.public() for a in attachments]
    adapter.hub.publish(bot_id, contract.MESSAGE_USER, echo)
    notice_id = "m_" + uuid.uuid4().hex[:16]
    adapter.hub.publish(bot_id, contract.MESSAGE_DELTA, {
        "message_id": notice_id, "turn_id": None, "role": "assistant", "text": NOTICE, "delta": NOTICE})
    adapter.hub.publish(bot_id, contract.MESSAGE_COMPLETED, {
        "message_id": notice_id, "turn_id": None, "role": "assistant", "text": NOTICE})
    return receipt
