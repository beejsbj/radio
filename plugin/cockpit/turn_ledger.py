"""Which turn is running for each bot, and which have finished (T-301).

Radio names a turn by the id the plugin gave it on ``turn.started``. To stop one turn and no other, the
plugin must know three things at the moment of the request: that the id is one it issued for that bot,
whether that turn is the one running now, and the gateway session it runs in. A turn that has finished
is remembered (a bounded number per bot) so that stopping it again is told apart from stopping an id that
never existed. Hermes-free: the adapter feeds it from its processing hooks.
"""
from __future__ import annotations

from collections import OrderedDict
from typing import Optional

RUNNING = "running"
FINISHED = "finished"


class TurnLedger:
    # A phone only ever asks about its latest turns; a restart forgets them all, and then 404 is right.
    REMEMBERED_PER_BOT = 256

    def __init__(self) -> None:
        self._running: dict[str, tuple[str, Optional[str]]] = {}
        self._finished: dict[str, "OrderedDict[str, None]"] = {}

    def start(self, bot_id: str, turn_id: str, session_key: Optional[str]) -> None:
        """A turn began. A turn of the same bot still marked running (its completion never came) is retired."""
        self.finish(bot_id)
        self._running[bot_id] = (turn_id, session_key)

    def finish(self, bot_id: str) -> None:
        """The bot's running turn ended, however it ended."""
        running = self._running.pop(bot_id, None)
        if running is None:
            return
        done = self._finished.setdefault(bot_id, OrderedDict())
        done[running[0]] = None
        while len(done) > self.REMEMBERED_PER_BOT:
            done.popitem(last=False)

    def retire_session(self, session_key: str) -> list[str]:
        """The agent run of the turn in this gateway session is over and something else is next in it (the
        runner dequeued a follow-up to run in the same call). That turn's id must not reach what runs next.
        Returns the bots whose running turn this retired."""
        retired = [bot_id for bot_id, (_turn_id, key) in self._running.items() if key == session_key]
        for bot_id in retired:
            self.finish(bot_id)
        return retired

    def lookup(self, bot_id: str, turn_id: str) -> Optional[tuple[str, Optional[str]]]:
        """``("running", session_key)``, ``("finished", None)``, or None when this bot never ran that turn."""
        running = self._running.get(bot_id)
        if running is not None and running[0] == turn_id:
            return RUNNING, running[1]
        if turn_id in self._finished.get(bot_id, ()):
            return FINISHED, None
        return None
