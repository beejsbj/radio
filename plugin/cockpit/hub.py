"""Per-bot event streams with a short replay buffer.

Every event gets a sequence number that is unique across the hub and increases over time, so a
client can reconnect with ``?after=<seq>`` (or ``Last-Event-ID``) and miss nothing still in the
buffer. The buffer is memory only: a gateway restart starts the numbering again, which clients
detect because the first event they get has a smaller ``seq`` than the last one they saw.
"""

from __future__ import annotations

import asyncio
import itertools
import logging
from collections import defaultdict, deque
import uuid
from typing import Any, Callable, Optional

from .contract import envelope, now_iso, stream_key
from .history import MessageLog

logger = logging.getLogger(__name__)

REPLAY_LIMIT = 500


class EventHub:
    def __init__(self, replay_limit: int = REPLAY_LIMIT, clock: Callable[[], str] = now_iso,
                 epoch: Optional[str] = None, log: Optional[MessageLog] = None):
        # What crossed the stream, kept for history pages and idempotent sends.
        self.log = log or MessageLog(":memory:")
        self._clock = clock
        self._seq = itertools.count(1)
        self._replay: dict[str, deque[dict[str, Any]]] = defaultdict(lambda: deque(maxlen=replay_limit))
        self._subscribers: dict[str, set[asyncio.Queue]] = defaultdict(set)
        self._listeners: list[Callable[[dict[str, Any]], None]] = []
        # A per-process id so clients can tell a restarted hub from a gap.
        self.epoch = epoch or uuid.uuid4().hex[:12]

    def add_listener(self, listener: Callable[[dict[str, Any]], None]) -> None:
        """``listener(event)`` is called, on the publishing thread, for every event after it is
        logged and buffered. It must not block; an exception it raises is logged and ignored."""
        self._listeners.append(listener)

    def publish(self, bot_id: str, event_type: str, data: dict[str, Any], *, conversation: Optional[str] = None,
                record: bool = True, notify: bool = True) -> dict[str, Any]:
        """``conversation`` names a conversation other than the bot's Radio one (T-268: a Bot Chat), whose
        stream is kept apart. ``record=False`` keeps the event out of the history log and ``notify=False``
        from the listeners (pushes): a Bot Chat's own messages live in its Hermes Agent session (ADR 0006)."""
        key = stream_key(bot_id, conversation)
        event = envelope(next(self._seq), event_type, bot_id, data, at=self._clock(), conversation=conversation)
        if record:
            self.log.record(event, key=key)
        self._replay[key].append(event)
        for queue in list(self._subscribers[key]):
            queue.put_nowait(event)
        if not notify:
            return event
        for listener in self._listeners:
            try:
                listener(event)
            except Exception:
                logger.exception("cockpit: an event listener failed")
        return event

    def replay(self, key: str, after: int = 0) -> list[dict[str, Any]]:
        """``key`` is a bot's id, or a ``contract.stream_key`` for another of its conversations."""
        return [e for e in self._replay[key] if e["seq"] > after]

    def subscribe(self, key: str, after: Optional[int] = None) -> "Subscription":
        """Buffered events after ``after`` (none when ``after`` is None), then live ones.
        Close the subscription when done (it is also a context manager)."""
        return Subscription(self, key, after)

    def subscriber_count(self, key: str) -> int:
        return len(self._subscribers[key])


class Subscription:
    def __init__(self, hub: EventHub, bot_id: str, after: Optional[int]):
        self._hub = hub
        self._bot_id = bot_id
        self._queue: asyncio.Queue = asyncio.Queue()
        hub._subscribers[bot_id].add(self._queue)
        self._last = 0
        if after is not None:
            for event in hub.replay(bot_id, after):
                self._queue.put_nowait(event)

    async def next(self, timeout: Optional[float] = None) -> Optional[dict[str, Any]]:
        """The next event, or None when ``timeout`` seconds pass without one."""
        while True:
            try:
                event = await asyncio.wait_for(self._queue.get(), timeout=timeout)
            except asyncio.TimeoutError:
                return None
            if event["seq"] > self._last:
                self._last = event["seq"]
                return event

    def close(self) -> None:
        self._hub._subscribers[self._bot_id].discard(self._queue)

    def __enter__(self) -> "Subscription":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()
