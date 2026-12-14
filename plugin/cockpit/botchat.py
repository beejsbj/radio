"""Bot Chat (T-268, ADR 0006): each bot's Hermes Agent session titled exactly "Bot Chat", shown to Radio
as one more conversation with that bot.

Bot Chat is the only session where a bot has ``message_agent``, so it is where Burooj can ask Otto to ask
the Librarian. Its truth lives in Hermes Agent, not in Radio's log: history pages and live changes are
read from the session itself, and Burooj's message is submitted into it. Radio keeps only his own sends
(id and text, under ``<bot>/bot-chat`` in ``history.db``) so a retry is answered as a duplicate.

Never: create a Bot Chat (Hermes Agent renames a plugin-made one aside), resume one by its title, or
rename one. A bot without one shows none.

This module imports nothing from Hermes Agent. ``Link`` is what it needs from the session; the real one,
which talks to Hermes Agent's gateway the way its Desktop and Webapp do, is in ``botchat_link.py``.
Nothing here logs a message's text: only bot ids, counts and outcomes.
"""

from __future__ import annotations

import asyncio
import logging
import re
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, AsyncIterator, Awaitable, Callable, Optional, Protocol

from . import contract
from .history import DEFAULT_PAGE, MAX_PAGE
from .hub import EventHub, Subscription

logger = logging.getLogger(__name__)

TITLE = "Bot Chat"
# Burooj's sends carry this before their client_message_id as the gateway's own idempotency key
# (``prompt.submit``'s ``submission_id``). The gateway stamps it on the user row it stores, which is how a
# row in the session is matched to the message Radio sent, exactly.
SUBMISSION_PREFIX = "cockpit:"
# How Hermes Agent's ``message_agent`` signs a bot's message in the recipient's Bot Chat
# (tools/message_agent_tool.py): ``Message from 🤖 <Name> (@<handle>): <text>``. A drift test pins it.
_FROM_BOT = re.compile(r"^Message from \U0001F916 (?P<name>.+?) \(@(?P<handle>[^)\s]+)\): ?", re.DOTALL)
# User rows the gateway writes itself rather than a person (gateway/response_filters.py
# MACHINERY_DISPLAY_KINDS, a drift test pins it): a finished background job, a delegation's result, the
# reply notification that wakes a bot that asked another one.
MACHINERY_KINDS = frozenset({"internal_notification", "process_complete", "async_delegation_complete"})
# What Hermes Agent stores for a turn that deliberately says nothing.
SILENT = "[SILENT]"

BUROOJ = {"kind": "burooj", "id": None, "name": "Burooj"}
NOTICE = {"kind": "notice", "id": None, "name": "Hermes Agent"}

# A watcher that lost its link tries again after this long, doubling up to the cap.
RETRY_SECONDS = 1.0
RETRY_CAP_SECONDS = 30.0
# A stream opens only once Radio knows where the session stands (the first watcher's first snapshot), so
# nothing stored between the stream opening and the client reading history is missed. Past this, 503.
BASELINE_SECONDS = 10.0
# Burooj's sends whose echo is out but whose stored row the watcher hasn't seen yet, at most this many.
PENDING_LIMIT = 256


class NoBotChat(LookupError):
    """The bot has no Bot Chat (or Radio can't reach Bot Chats on this Hermes Agent)."""


class LinkFailed(RuntimeError):
    """The gateway could not be reached, or is briefly unable (draining for a restart, busy): sending again
    later may work. For a send, nothing was admitted that a retry with the same id could duplicate: the
    gateway's idempotency key makes a retry the same admission."""


class Refused(LinkFailed):
    """The gateway received the request and refused it for good (``reason``, its bounded code, such as
    ``invalid_params`` or ``permission_denied``): the same request gets the same answer, so a client must
    not retry it."""

    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class Ref:
    """A Bot Chat: ``session_id`` is the session its lineage resolves to now (the compression tip), and
    ``root_id`` the one holding the title, which names the history log."""
    session_id: str
    root_id: str


@dataclass
class Update:
    """What a watch saw: the whole transcript again (``rows``), and/or whether the bot is working."""
    rows: Optional[list[dict[str, Any]]] = None
    working: Optional[bool] = None


class Link(Protocol):
    """What Radio needs from a bot's Bot Chat. ``available`` is False when this Hermes Agent lacks what the
    link uses: Bot Chat is then hidden, never an error."""
    available: bool

    async def find(self, bot_id: str) -> Optional[Ref]: ...

    async def transcript(self, bot_id: str, ref: Ref) -> list[dict[str, Any]]:
        """The session's rows as the gateway projects them for its own clients: ``role``, ``text``,
        ``row_id``, ``timestamp``, ``display_kind``, ``display_metadata``."""
        ...

    async def submit(self, bot_id: str, ref: Ref, text: str, submission_id: str) -> dict[str, Any]:
        """Admit ``text`` into the session once per ``submission_id``. Raises LinkFailed."""
        ...

    def watch(self, bot_id: str, ref: Ref) -> AsyncIterator[Update]:
        """Updates until cancelled; ends or raises LinkFailed when the link drops."""
        ...


def _iso(seconds: float) -> str:
    return datetime.fromtimestamp(seconds, timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _log_id(ref: Ref) -> str:
    """The log a Bot Chat's positions belong to: a replaced Bot Chat is a new log."""
    return f"botchat-{ref.root_id}"


def submission_id(client_message_id: str) -> str:
    return SUBMISSION_PREFIX + client_message_id


def translate(rows: list[dict[str, Any]], bot: dict[str, Any], served: set[str]) -> list[dict[str, Any]]:
    """The session's rows as contract messages, oldest first. Each says who sent it (``sender``): Burooj, the
    bot whose Bot Chat it is, another bot (a message ``message_agent`` delivered), or a gateway notice. Only
    Burooj's own words have role ``user``; everything else is ``assistant``. ``position`` is the row's
    durable id. Rows the gateway hides from its own clients are already gone from ``rows``."""
    own = {"kind": "bot", "id": bot["id"], "name": bot["name"]}
    out: list[dict[str, Any]] = []
    created_at = None
    for row in rows:
        role, text, row_id = row.get("role"), row.get("text"), row.get("row_id")
        if role not in ("user", "assistant") or not isinstance(text, str) or not text.strip():
            continue
        if not isinstance(row_id, int) or isinstance(row_id, bool):
            continue  # not stored yet: no position to page by
        ts = row.get("timestamp")
        # A row without a time takes the one before it, so the order by time never runs backwards.
        if isinstance(ts, (int, float)) and not isinstance(ts, bool) and ts > 0:
            created_at = _iso(float(ts))
        meta = row.get("display_metadata") if isinstance(row.get("display_metadata"), dict) else {}
        message_id, client_message_id = f"bc_{row_id}", None
        if role == "assistant":
            if text.strip() == SILENT:
                continue
            sender = own
        elif row.get("display_kind") in MACHINERY_KINDS:
            role, sender = "assistant", NOTICE
        elif (signed := _FROM_BOT.match(text)) is not None:
            handle = signed.group("handle")
            role, sender = "assistant", {"kind": "bot", "id": handle if handle in served else None,
                                         "name": signed.group("name")}
            text = text[signed.end():]
        else:
            sender = BUROOJ
            sent = meta.get("submission_id")
            if isinstance(sent, str) and sent.startswith(SUBMISSION_PREFIX) and len(sent) > len(SUBMISSION_PREFIX):
                # Radio's own send: the same id the phone holds it under, so its bubble and this row are one.
                message_id = client_message_id = sent[len(SUBMISSION_PREFIX):]
        out.append({
            "position": row_id,
            "message_id": message_id,
            "client_message_id": client_message_id,
            "role": role,
            "sender": dict(sender),
            "text": text,
            "complete": True,
            "created_at": created_at,
            "kind": contract.DEFAULT_MESSAGE_KIND,
            "attachments": [],
        })
    return out


def page(messages: list[dict[str, Any]], before: Optional[int], limit: int) -> tuple[list[dict[str, Any]], Optional[int]]:
    """The newest ``limit`` messages below position ``before``, oldest first, and the next ``before``."""
    limit = max(1, min(int(limit), MAX_PAGE))
    older = [m for m in messages if before is None or m["position"] < before]
    chosen = older[-limit:]
    more = len(older) > len(chosen)
    return chosen, (chosen[0]["position"] if more and chosen else None)


@dataclass
class _Follow:
    """Where Radio stands in one bot's Bot Chat. It outlives the watcher, so a watcher started again (a
    client reconnecting with ``after``, a dropped link) publishes what was stored while none ran."""
    # Set once the running watcher has read the session; cleared when a watcher starts or loses the session.
    ready: asyncio.Event = field(default_factory=asyncio.Event)
    root_id: Optional[str] = None  # the Bot Chat ``known`` belongs to
    known: Optional[int] = None  # the newest row id published or left to history
    # Burooj's sends whose echo went out (or is going out) on the stream, by client_message_id, until the
    # watcher sees their stored row: that row is then not published a second time.
    pending: dict[str, None] = field(default_factory=dict)
    working: bool = False


class BotChats:
    """The Bot Chat conversations: listing, history pages, sending, and the live stream.

    ``bots`` answers the bots served now (``contract.bot`` dicts), so a sender is named the way the bot list
    names it. The stream for a Bot Chat is the hub's ``<bot>/bot-chat`` stream. While a client listens to it,
    a watcher follows the session and publishes each new row once, as a whole message, plus the bot's
    working and idle status.
    """

    def __init__(self, link: Link, hub: EventHub, bots: Callable[[], Awaitable[list[dict[str, Any]]]]):
        self.link = link
        self.hub = hub
        self._bots = bots
        self._follows: dict[str, _Follow] = {}
        self._watchers: dict[str, asyncio.Task] = {}

    @property
    def available(self) -> bool:
        return bool(getattr(self.link, "available", False))

    async def _bot(self, bot_id: str) -> tuple[dict[str, Any], set[str]]:
        bots = await self._bots()
        served = {b["id"]: b for b in bots}
        if bot_id not in served:
            from .server import UnknownBot
            raise UnknownBot(bot_id)
        return served[bot_id], set(served)

    async def _ref(self, bot_id: str) -> Ref:
        if not self.available:
            raise NoBotChat(bot_id)
        try:
            ref = await self.link.find(bot_id)
        except Exception as exc:
            # The failure's type only: no traceback, whose text could hold anything.
            logger.warning("cockpit: could not look for %s's Bot Chat (%s)", bot_id, type(exc).__name__)
            raise NoBotChat(bot_id) from None
        if ref is None:
            raise NoBotChat(bot_id)
        return ref

    async def which(self, bot_ids: list[str]) -> set[str]:
        """The bots that have a Bot Chat now. A lookup that fails counts as none."""
        if not self.available:
            return set()

        async def one(bot_id: str) -> Optional[str]:
            try:
                return bot_id if await self.link.find(bot_id) is not None else None
            except Exception as exc:
                logger.warning("cockpit: could not look for %s's Bot Chat (%s)", bot_id, type(exc).__name__)
                return None

        return {b for b in await asyncio.gather(*(one(b) for b in bot_ids)) if b}

    async def history(self, bot_id: str, before: Optional[int] = None, limit: int = DEFAULT_PAGE) -> dict[str, Any]:
        """A history page, in the shape of the Radio conversation's, read from the session.

        shortcut: the page comes from the transcript the gateway hands its clients, which is the lineage's
        current segment: after a compaction, rows from before it are not served. Upgrade by walking the
        lineage (``store.lineage``) when Burooj needs to scroll past one."""
        bot, served = await self._bot(bot_id)
        ref = await self._ref(bot_id)
        rows = await self.link.transcript(bot_id, ref)
        messages, next_before = page(translate(rows, bot, served), before, limit)
        return {"log_id": _log_id(ref), "messages": messages, "next_before": next_before}

    async def send(self, bot_id: str, text: str, client_message_id: str) -> dict[str, Any]:
        """Submit Burooj's message into the bot's Bot Chat, and echo it on the Bot Chat's stream (which also
        keeps it in the log, for the duplicate answer). The caller holds the ``(bot, id)`` claim."""
        await self._bot(bot_id)
        ref = await self._ref(bot_id)
        follow = self._follow_of(bot_id)
        # Marked before the submit: the watcher may see the stored row before the gateway answers, and the
        # echo below is then the only ``message.user`` for it.
        follow.pending[client_message_id] = None
        while len(follow.pending) > PENDING_LIMIT:
            del follow.pending[next(iter(follow.pending))]
        try:
            await self.link.submit(bot_id, ref, text, submission_id(client_message_id))
        except LinkFailed:
            if client_message_id in follow.pending:
                del follow.pending[client_message_id]
                raise
            # The watcher already saw the row stored: the gateway admitted it and only its answer was lost.
            logger.info("cockpit: a message into %s's Bot Chat was stored though the gateway's answer was lost",
                        bot_id)
        self.hub.publish(bot_id, contract.MESSAGE_USER, {
            "message_id": client_message_id, "client_message_id": client_message_id, "text": text,
            "kind": contract.DEFAULT_MESSAGE_KIND, "sender": dict(BUROOJ), "log_id": _log_id(ref)},
            conversation=contract.BOT_CHAT, notify=False)
        logger.info("cockpit: submitted a message into %s's Bot Chat", bot_id)
        return {"client_message_id": client_message_id, "message_id": client_message_id}

    def _follow_of(self, bot_id: str) -> _Follow:
        return self._follows.setdefault(bot_id, _Follow())

    # The live stream ------------------------------------------------------------------------------

    @asynccontextmanager
    async def subscribe(self, bot_id: str, after: Optional[int]) -> AsyncIterator[Subscription]:
        """The Bot Chat's stream, with a watcher following the session while anyone listens. Entered only
        once the watcher knows where the session stands; LinkFailed when it can't learn that in time."""
        key = contract.stream_key(bot_id, contract.BOT_CHAT)
        follow = self._follow_of(bot_id)
        with self.hub.subscribe(key, after, bounded=True) as subscription:
            if bot_id not in self._watchers:
                follow.working = False
                # Every stream that starts a watcher waits for that watcher's first look, not only the first
                # stream after a restart. ``known`` is kept, so nothing stored meanwhile is lost.
                follow.ready.clear()
                self._watchers[bot_id] = asyncio.ensure_future(self._watch(bot_id))
            try:
                try:
                    await asyncio.wait_for(follow.ready.wait(), BASELINE_SECONDS)
                except asyncio.TimeoutError:
                    raise LinkFailed("no first snapshot") from None
                yield subscription
            finally:
                subscription.close()
                if self.hub.subscriber_count(key) == 0:
                    watcher = self._watchers.pop(bot_id, None)
                    if watcher is not None:
                        watcher.cancel()

    async def close(self) -> None:
        """Stop every watcher, and wait until each has."""
        watchers = list(self._watchers.values())
        self._watchers.clear()
        for watcher in watchers:
            watcher.cancel()
        await asyncio.gather(*watchers, return_exceptions=True)

    async def _watch(self, bot_id: str) -> None:
        delay = RETRY_SECONDS
        told: Optional[str] = None  # the refusal whose traceback was logged: not again on every retry
        while True:
            try:
                await self._follow(bot_id)
                delay = RETRY_SECONDS
                told = None
            except asyncio.CancelledError:
                raise
            except NoBotChat:
                self._follow_of(bot_id).ready.clear()
                # none yet: look again later, without a warning every time
            except Refused as exc:
                self._follow_of(bot_id).ready.clear()
                if exc.reason != told:
                    # Safe with its traceback: a refusal carries only the gateway's bounded reason code.
                    logger.warning("cockpit: Hermes Agent refused %s's Bot Chat (%s); trying again", bot_id,
                                   exc.reason, exc_info=exc)
                    told = exc.reason
                else:
                    logger.debug("cockpit: Hermes Agent still refuses %s's Bot Chat (%s)", bot_id, exc.reason)
            except Exception as exc:
                self._follow_of(bot_id).ready.clear()
                told = None
                # No content: the type of failure only (the gateway's own errors carry no message text).
                logger.warning("cockpit: lost %s's Bot Chat (%s); trying again", bot_id, type(exc).__name__)
            await asyncio.sleep(delay)
            delay = min(delay * 2, RETRY_CAP_SECONDS)

    async def _follow(self, bot_id: str) -> None:
        bot, served = await self._bot(bot_id)
        ref = await self._ref(bot_id)
        follow = self._follow_of(bot_id)
        if follow.root_id is not None and follow.root_id != ref.root_id:
            # Hermes Agent replaced the Bot Chat (a /new, a rename aside): all of the new one is new here.
            logger.info("cockpit: %s's Bot Chat was replaced; following the new one", bot_id)
            follow.known = 0
        follow.root_id = ref.root_id
        me = asyncio.current_task()
        async for update in self.link.watch(bot_id, ref):
            if self._watchers.get(bot_id) is not me:
                return
            # Working shows before what the turn wrote, idle after it.
            if update.working is True and not follow.working:
                self._status(bot_id, follow, True)
            if update.rows is not None:
                messages = translate(update.rows, bot, served)
                if follow.known is None:
                    # What was there when Radio first followed is history's to serve, not the stream's.
                    follow.known = max((m["position"] for m in messages), default=0)
                fresh = []
                for m in messages:
                    # By ``client_message_id``, which only Radio's own rows carry: a row id (``bc_<n>``) can
                    # never match a send, whatever id the phone chose.
                    if m["client_message_id"] in follow.pending:
                        del follow.pending[m["client_message_id"]]  # its echo is the stream's message.user
                    elif m["position"] > follow.known:
                        fresh.append(m)
                follow.known = max([follow.known, *(m["position"] for m in messages)])
                follow.ready.set()
                for message in fresh:
                    self._publish(bot_id, message, _log_id(ref))
                if fresh:
                    logger.info("cockpit: %d new message(s) in %s's Bot Chat", len(fresh), bot_id)
            if update.working is False and follow.working:
                self._status(bot_id, follow, False)

    def _status(self, bot_id: str, follow: _Follow, working: bool) -> None:
        follow.working = working
        self.hub.publish(bot_id, contract.STATUS, {"state": "working" if working else "idle", "turn_id": None},
                         conversation=contract.BOT_CHAT, record=False, notify=False)

    def _publish(self, bot_id: str, message: dict[str, Any], log_id: str) -> None:
        publish = lambda kind, data: self.hub.publish(bot_id, kind, data, conversation=contract.BOT_CHAT,  # noqa: E731
                                                      record=False, notify=False)
        if message["role"] == "user":
            publish(contract.MESSAGE_USER, {
                "message_id": message["message_id"], "client_message_id": message["client_message_id"],
                "text": message["text"], "kind": contract.DEFAULT_MESSAGE_KIND, "sender": message["sender"],
                "position": message["position"], "created_at": message["created_at"], "log_id": log_id})
            return
        # A whole message, as a bot message outside a turn arrives on the Radio stream: one delta, then done.
        # shortcut: no streaming partials; a reply appears when the gateway has stored it. Upgrade by
        # forwarding the gateway's ``message.delta`` frames under the id the stored row will get.
        body = {"message_id": message["message_id"], "turn_id": None, "role": "assistant",
                "text": message["text"], "sender": message["sender"], "position": message["position"],
                "created_at": message["created_at"], "log_id": log_id}
        publish(contract.MESSAGE_DELTA, {**body, "delta": message["text"]})
        publish(contract.MESSAGE_COMPLETED, body)
