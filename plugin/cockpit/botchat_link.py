"""The link from Radio to a bot's Bot Chat in Hermes Agent (T-268, ADR 0006).

It does what Hermes Agent's Desktop and Webapp do to open a bot's Bot Chat, and what Hermes Agent's own Bot
Chat delivery does from inside the gateway (``bots/live_delivery.py``):

- **Find** it by its exact title in the profile's session store, read-only, the way
  ``bots/live_delivery._bot_chat_tip`` does: the row titled "Bot Chat", resolved to its lineage's tip.
- **Read and follow** it over the gateway's own WebSocket client protocol: dial the profile's gateway
  (``discover_gateway_endpoint``, a ticket from its private control socket, ``GatewayClient``), then
  ``session.resume`` the session by its id. The snapshot holds the transcript, and the socket then carries the
  session's events.
- **Send** with ``prompt.submit`` on that socket, with ``submission_id`` as the gateway's own idempotency key.

It never creates a session, resumes one by title, or renames one: only ``session.resume`` by id and
``prompt.submit`` go over the socket.

shortcut: none of this is on Hermes Agent's published plugin API. ``REQUIRED`` lists every internal used;
``tests/test_botchat_hermes.py`` pins each, and when one is missing ``available`` is False and Radio hides Bot
Chat (the bot list says ``bot_chat: false``) rather than failing. Move to a ctx method if Hermes Agent ever
publishes one.
"""

from __future__ import annotations

import asyncio
import importlib
import logging
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, AsyncIterator, Awaitable, Callable, Optional

from .botchat import TITLE, LinkFailed, Ref, Refused, Update

logger = logging.getLogger(__name__)

# module -> names the link uses from it.
REQUIRED: dict[str, tuple[str, ...]] = {
    "persistence_assembly": ("open_persistence_reader", "profile_scope", "store_exists"),
    "hermes_cli.gateway_runtime": ("discover_gateway_endpoint",),
    "hermes_cli.gateway_client": ("GatewayClient", "GatewayClientError", "GatewayRPCError", "_session_ticket",
                                  "gateway_ws_target", "gateway_owner_keepalive", "GATEWAY_WS_PROTOCOL",
                                  "DEFAULT_MAX_FRAME_BYTES"),
    "websockets.asyncio.client": ("connect",),
}

# The gateway's refusals that say "not now" rather than "never": it is draining for a restart, or busy.
# Every other refusal it sends (``invalid_params``, ``permission_denied``, ``not_found``,
# ``admission_conflict``, ...) is for good, and a client must not retry it (``Refused``).
TRANSIENT_REASONS = frozenset({"draining", "restart_wait", "busy", "session_busy", "unavailable",
                               "request_failed", "timeout"})

# Events that only say the bot is still writing: they mark it working, and need no fresh transcript.
_PARTIAL = frozenset({"message.delta", "reasoning.delta", "thinking.delta", "tool.progress"})
# Without any event for this long, read the transcript again anyway: a missed frame is never missed for long.
POLL_SECONDS = 30.0
# Events arriving together are read as one: wait this long after the first before reading the transcript.
SETTLE_SECONDS = 0.5


def missing() -> Optional[str]:
    """The first internal this Hermes Agent lacks, as ``module.name``, or None when it has them all."""
    for module, names in REQUIRED.items():
        try:
            loaded = importlib.import_module(module)
        except Exception:
            return module
        for name in names:
            if not hasattr(loaded, name):
                return f"{module}.{name}"
    return None


def find_in_store(home: Path) -> Optional[Ref]:
    """Blocking. The profile's Bot Chat, or None when it has no session store or no Bot Chat. Reads only the
    session rows' ids and titles, never a message."""
    from persistence_assembly import open_persistence_reader, profile_scope, store_exists

    if not store_exists(profile_scope(home=home)):
        return None
    with open_persistence_reader(home) as store:
        row = store.sessions.get_by_title(TITLE)
        if row is None:
            return None
        return Ref(session_id=store.lineage.tip(row.session_id) or row.session_id, root_id=row.session_id)


class HermesBotChatLink:
    """``homes`` answers each served bot's profile home, by bot id."""

    def __init__(self, homes: Callable[[], Awaitable[dict[str, Path]]]):
        self._homes = homes
        problem = missing()
        self.available = problem is None
        if problem:
            logger.warning("cockpit: Bot Chat is hidden: this Hermes Agent has no %s", problem)

    async def _home(self, bot_id: str) -> Path:
        home = (await self._homes()).get(bot_id)
        if home is None:
            raise LinkFailed("no profile home")
        return Path(home)

    async def find(self, bot_id: str) -> Optional[Ref]:
        homes = await self._homes()
        if bot_id not in homes:
            return None
        return await asyncio.to_thread(find_in_store, Path(homes[bot_id]))

    @asynccontextmanager
    async def _connect(self, bot_id: str):
        """A ``GatewayClient`` on the bot's profile gateway. Never starts a gateway: one that isn't
        running is a LinkFailed. Mirrors ``bots/live_delivery._authority_rpc``."""
        from hermes_cli.gateway_client import (DEFAULT_MAX_FRAME_BYTES, GATEWAY_WS_PROTOCOL, GatewayClient,
                                               GatewayClientError, _session_ticket, gateway_owner_keepalive,
                                               gateway_ws_target)
        from hermes_cli.gateway_runtime import discover_gateway_endpoint
        from websockets.asyncio.client import connect

        home = (await self._home(bot_id)).resolve()
        try:
            discovery = await asyncio.to_thread(discover_gateway_endpoint, home, timeout=5)
            if discovery.state != "ready" or discovery.endpoint is None:
                raise LinkFailed(f"gateway {discovery.state}")
            # Like ``outside_restart_wait()``: a restart's after-turn wait refuses this socket rather than admit
            # it, so an open Radio stream never holds a restart (or an update) behind it. A socket already
            # open when the wait begins is cut by the gateway, and the watcher's retries are refused until the
            # new gateway is up.
            ticket = await asyncio.to_thread(_session_ticket, home, discovery.endpoint, refuse_restart_wait=True)
            url, protocols = gateway_ws_target(discovery.endpoint, ticket)
        except LinkFailed:
            raise
        except Exception as exc:
            raise LinkFailed(type(exc).__name__) from exc
        try:
            async with connect(url, subprotocols=protocols, open_timeout=10, max_size=DEFAULT_MAX_FRAME_BYTES,
                               proxy=None, **gateway_owner_keepalive(url)) as ws:
                if ws.subprotocol != GATEWAY_WS_PROTOCOL:
                    raise LinkFailed("protocol mismatch")
                async with GatewayClient(ws) as client:
                    yield client
        except LinkFailed:
            raise
        except (GatewayClientError, OSError, TimeoutError) as exc:
            raise LinkFailed(type(exc).__name__) from exc

    @staticmethod
    async def _rpc(client: Any, method: str, **params: Any) -> dict[str, Any]:
        """One RPC. A refusal is Refused (for good) or LinkFailed (not now), naming only the gateway's bounded
        reason code (``str(GatewayRPCError)``; its ``code`` is the JSON-RPC number). A lost answer is a
        LinkFailed naming the failure's type."""
        from hermes_cli.gateway_client import GatewayRPCError

        try:
            result = await client.rpc(method, **params)
        except GatewayRPCError as exc:
            reason = str(exc) or "request_failed"
            raise (LinkFailed(reason) if reason in TRANSIENT_REASONS else Refused(reason)) from exc
        except Exception as exc:
            raise LinkFailed(type(exc).__name__) from exc
        return result if isinstance(result, dict) else {}

    async def _resume(self, client: Any, ref: Ref, *, messages: bool) -> dict[str, Any]:
        # By id only: a resume by title can create the session, and only Hermes Agent may make a Bot Chat.
        return await self._rpc(client, "session.resume", session_id=ref.session_id, omit_messages=not messages)

    async def transcript(self, bot_id: str, ref: Ref) -> list[dict[str, Any]]:
        async with self._connect(bot_id) as client:
            snapshot = await self._resume(client, ref, messages=True)
        rows = snapshot.get("messages")
        return rows if isinstance(rows, list) else []

    async def submit(self, bot_id: str, ref: Ref, text: str, submission_id: str) -> dict[str, Any]:
        async with self._connect(bot_id) as client:
            # The gateway takes a prompt only on a socket that has resumed the session.
            snapshot = await self._resume(client, ref, messages=False)
            stored = str(snapshot.get("stored_session_id") or ref.session_id)
            return await self._rpc(client, "prompt.submit", session_id=stored, text=text, submission_id=submission_id)

    async def watch(self, bot_id: str, ref: Ref) -> AsyncIterator[Update]:
        """Ends when the socket closes, or when the bot's Bot Chat is no longer ``ref`` (Hermes Agent
        replaced it, renamed it aside, or compacted it to a new tip): the caller looks it up again."""
        async with self._connect(bot_id) as client:
            snapshot = await self._resume(client, ref, messages=True)
            stored = str(snapshot.get("stored_session_id") or ref.session_id)
            yield Update(rows=_rows(snapshot), working=bool(snapshot.get("running")))
            while True:
                kinds = await _next_events(client, stored)
                if kinds is None:
                    return  # the socket closed: the caller reconnects
                if kinds and kinds <= _PARTIAL:
                    yield Update(working=True)
                    continue
                # After a batch of changes, and on every quiet poll: is this still the Bot Chat?
                if await self.find(bot_id) != ref:
                    return
                snapshot = await self._resume(client, ref, messages=True)
                stored = str(snapshot.get("stored_session_id") or stored)
                yield Update(rows=_rows(snapshot), working=bool(snapshot.get("running")))


def _rows(snapshot: dict[str, Any]) -> list[dict[str, Any]]:
    rows = snapshot.get("messages")
    return rows if isinstance(rows, list) else []


async def _next_events(client: Any, session_id: str) -> Optional[set[str]]:
    """The types of the next events for this session, gathered for a moment; an empty set when
    ``POLL_SECONDS`` pass with none; None when the socket has closed."""
    kinds: set[str] = set()
    deadline: Optional[float] = None
    loop = asyncio.get_running_loop()
    while True:
        wait = POLL_SECONDS if deadline is None else deadline - loop.time()
        if wait <= 0:
            return kinds
        try:
            frame = await asyncio.wait_for(client.events.get(), wait)
        except asyncio.TimeoutError:
            return kinds
        if isinstance(frame, Exception):
            return None
        params = frame.get("params") if isinstance(frame, dict) else None
        if not isinstance(params, dict) or params.get("session_id") != session_id:
            continue
        kinds.add(str(params.get("type") or ""))
        if not kinds <= _PARTIAL and deadline is None:
            deadline = loop.time() + SETTLE_SECONDS
        elif kinds <= _PARTIAL:
            return kinds
