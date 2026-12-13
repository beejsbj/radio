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

from .contract import envelope, now_iso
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

    def publish(self, bot_id: str, event_type: str, data: dict[str, Any]) -> dict[str, Any]:
        event = envelope(next(self._seq), event_type, bot_id, data, at=self._clock())
        self.log.record(event)
        self._replay[bot_id].append(event)
        for queue in list(self._subscribers[bot_id]):
            queue.put_nowait(event)
        for listener in self._listeners:
            try:
                listener(event)
            except Exception:
                logger.exception("cockpit: an event listener failed")
        return event

    def replay(self, bot_id: str, after: int = 0) -> list[dict[str, Any]]:
        return [e for e in self._replay[bot_id] if e["seq"] > after]

    def subscribe(self, bot_id: str, after: Optional[int] = None) -> "Subscription":
        """Buffered events after ``after`` (none when ``after`` is None), then live ones.
        Close the subscription when done (it is also a context manager)."""
        return Subscription(self, bot_id, after)

    def subscriber_count(self, bot_id: str) -> int:
        return len(self._subscribers[bot_id])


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
