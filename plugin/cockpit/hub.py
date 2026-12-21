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


class StreamDropped(Exception):
    """A bounded subscription can no longer be served in order: its reader fell more than its queue behind, or
    it asked to resume from a seq the replay buffer no longer holds. Only that stream is told to resync
    (``stream.resync``); the epoch is the backend's and changes only when it restarts."""


class EventHub:
    def __init__(self, replay_limit: int = REPLAY_LIMIT, clock: Callable[[], str] = now_iso,
                 epoch: Optional[str] = None, log: Optional[MessageLog] = None):
        # What crossed the stream, kept for history pages and idempotent sends.
        self.log = log or MessageLog(":memory:")
        self._clock = clock
        self._seq = itertools.count(1)
        self._replay: dict[str, deque[dict[str, Any]]] = defaultdict(lambda: deque(maxlen=replay_limit))
        self._replay_limit = replay_limit
        # The newest seq each stream's buffer has let go of: a client resuming from before it may have missed some.
        self._evicted: dict[str, int] = {}
        self._subscribers: dict[str, set["Subscription"]] = defaultdict(set)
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
        buffer = self._replay[key]
        if len(buffer) == buffer.maxlen:
            self._evicted[key] = buffer[0]["seq"]
        buffer.append(event)
        for subscription in list(self._subscribers[key]):
            subscription._offer(event)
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

    def subscribe(self, key: str, after: Optional[int] = None, *, bounded: bool = False) -> "Subscription":
        """Buffered events after ``after`` (none when ``after`` is None), then live ones.
        Close the subscription when done (it is also a context manager).

        ``bounded`` (a Bot Chat's stream): its reader is dropped (``StreamDropped``) rather than held in memory
        once a whole buffer behind, or at once when ``after`` is older than the buffer holds. Unbounded (the
        Radio conversation's stream, as before T-268) keeps every event for its reader.
        shortcut: the Radio stream stays unbounded until the app's call engine reads ``stream.resync``."""
        return Subscription(self, key, after, bounded=bounded)

    def subscriber_count(self, key: str) -> int:
        return len(self._subscribers[key])

    def _drop(self, subscription: "Subscription") -> None:
        """Only this subscription: its client is told to resync, and no other stream notices."""
        self._subscribers[subscription._bot_id].discard(subscription)
        logger.warning("cockpit: told a stream that fell %d events behind to resync",
                       subscription._queue.maxsize)  # no content: a count


class Subscription:
    def __init__(self, hub: EventHub, bot_id: str, after: Optional[int], *, bounded: bool = False):
        self._hub = hub
        self._bot_id = bot_id
        # Bounded: a reader this far behind is dropped (``StreamDropped``) rather than held in memory. Room for
        # a whole replay (a client reconnecting with ``after=0``) and as much again live, so only a reader a
        # whole buffer behind live events is dropped: one just handed a full replay never is.
        self._queue: asyncio.Queue = asyncio.Queue(maxsize=2 * hub._replay_limit if bounded else 0)
        self.dropped = False
        self._last = 0
        self.live_after: Optional[int] = None
        # Capture this with registration. Radio can be resuming a saved zero, even though
        # Bot Chat uses zero to request just the retained history.
        self.replay_gap = after is not None and after < hub._evicted.get(bot_id, 0)
        if bounded and after and self.replay_gap:
            self.dropped = True  # the buffer has let go of events it would have to replay: resync
            return
        hub._subscribers[bot_id].add(self)
        if after is not None:
            for event in hub.replay(bot_id, after):
                self._queue.put_nowait(event)
        else:
            # Snapshot in the same event-loop turn as registration, before sending headers.
            buffer = hub._replay[bot_id]
            self.live_after = buffer[-1]["seq"] if buffer else 0

    def _offer(self, event: dict[str, Any]) -> None:
        try:
            self._queue.put_nowait(event)
        except asyncio.QueueFull:
            self.dropped = True
            self._hub._drop(self)

    @property
    def last(self) -> int:
        """The seq of the last event handed out, 0 before any."""
        return self._last

    async def next(self, timeout: Optional[float] = None) -> Optional[dict[str, Any]]:
        """The next event, or None when ``timeout`` seconds pass without one. Raises StreamDropped once the
        reader fell too far behind."""
        while True:
            if self.dropped:
                raise StreamDropped()
            try:
                event = await asyncio.wait_for(self._queue.get(), timeout=timeout)
            except asyncio.TimeoutError:
                return None
            if event["seq"] > self._last:
                self._last = event["seq"]
                return event

    def close(self) -> None:
        self._hub._subscribers[self._bot_id].discard(self)

    def __enter__(self) -> "Subscription":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()
