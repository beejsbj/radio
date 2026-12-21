"""Live mode's routes (T-225), kept out of server.py: the credential, the bots' summaries, Radio's transcript.

- ``POST /cockpit/v0/live/credential``: a short-lived credential for one live call. The provider's key stays here.
  At most ``MINTS_PER_MINUTE`` a device: a stolen device key can mint at most that many credentials a minute. It
  doesn't bound sessions (each credential opens any number for its minute); what they spend is capped by the
  live account (``docs/dev.md``, "Before going live").
- ``GET /cockpit/v0/bots/{bot}/summary``: what the bot's memory holds, capped. Read-only: the path has no
  other method, and nothing behind it writes.
- ``POST /cockpit/v0/live/tools/{name}`` (T-226): runs one of the live voice's read tools (``live_tools``) for the
  phone, which relays the output to the live voice. Read only: it starts no run, writes nothing, and touches no
  bot's session (ADR 0002). Logs the tool's name, outcome and time only.
- ``POST /cockpit/v0/live/transcript``: a stretch of a live call (Burooj's lines and the live voice's) kept in
  the plugin's log as **Radio's own conversation** (ADR 0004's log, under the key ``radio``). It never goes into
  a bot's history or a Hermes Agent session, and it starts nothing (ADR 0002). No route reads it back yet: no
  client needs one (PR #36 round 2).

Radio is the app, not a bot (Burooj, 2026-12-15): no bot may be called ``radio``, since its log key would be
this conversation's. The transcript route refuses while one is.

Every body here is data the phone or the provider made: none of it is logged.
"""

from __future__ import annotations

import asyncio
import json
import sqlite3
import time
from collections import deque
from typing import Any, Callable, Optional

from aiohttp import web

from . import contract
from . import live as livemode
from . import live_tools
from .history import TranscriptConflict

MAX_LINES = 20
MAX_LINE = 32_000
MAX_KEY = 200  # leaves room for the ".<n>" each line's id adds, inside the contract's 255
SPEAKERS = ("burooj", "live_voice")
# A call mints one credential as it starts: a few a minute allows quick restarts (PR #36 round 2, Opus 2).
MINTS_PER_MINUTE = 4


def _json(body: dict[str, Any], status: int = 200, **headers: str) -> web.Response:
    return web.json_response(body, status=status, headers=headers or None)


def _error(code: str, message: str, status: int, **extra: Any) -> web.Response:
    body = contract.error_body(code, message)
    body["error"].update(extra)
    return _json(body, status)


def _now() -> float:
    """The mint limit's clock: the gateway's own, never the phone's or the wall's."""
    return time.monotonic()


def line_id(client_message_id: str, index: int) -> str:
    return f"{client_message_id}.{index}"


def add_routes(app: web.Application, base: str, bridge: Any, hub: Any, live: Optional[livemode.Live],
               unknown_bot: type[Exception], device_key: Any = None,
               clock: Optional[Callable[[], float]] = None) -> None:
    clock = clock or _now
    mints: dict[str, deque[float]] = {}

    def may_mint(request: web.Request) -> bool:
        """At most ``MINTS_PER_MINUTE`` credentials a device, over any minute."""
        device = getattr(request.get(device_key) if device_key is not None else None, "device_id", "")
        now = clock()
        recent = mints.setdefault(device, deque())
        while recent and now - recent[0] >= 60:
            recent.popleft()
        if len(recent) >= MINTS_PER_MINUTE:
            return False
        recent.append(now)
        return True

    async def bot_named(bot_id: str) -> Optional[dict[str, Any]]:
        return next((b for b in await bridge.list_bots() if b["id"] == bot_id), None)

    async def summary_of(bot_id: str) -> Optional[dict[str, Any]]:
        read = getattr(bridge, "bot_summary", None)
        if read is None:
            return None
        try:
            return await read(bot_id)
        except unknown_bot:
            return None

    async def credential(request: web.Request) -> web.Response:
        if live is None:
            return _error("live_off", "Live mode isn't set up on this backend: use direct mode.", 503)
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _error("bad_request", "Body must be JSON.", 400)
        bot_id = body.get("bot") if isinstance(body, dict) else None
        if not isinstance(bot_id, str) or not bot_id:
            return _error("bad_request", "bot must be a bot id.", 400)
        bot = await bot_named(bot_id)
        if bot is None:
            return _error("unknown_bot", f"No bot {bot_id!r} here.", 404)
        if not may_mint(request):
            response = _error("rate_limited", "Too many live credentials asked for: use direct mode for now.", 429)
            response.headers["Retry-After"] = "60"
            return response
        try:
            minted = await live.mint(bot_id, bot["name"], summary_of, await bridge.list_bots())
        except livemode.LiveOff:
            return _error("live_off", "Live mode isn't set up on this backend: use direct mode.", 503)
        except livemode.LiveRefused as exc:
            return _error("live_refused", f"The live voice's provider refused ({exc.reason}): use direct mode.",
                          503, reason=exc.reason)
        # A credential is a secret while it lasts: never cached on the way.
        return _json(minted, **{"Cache-Control": "no-store"})

    async def summary(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        if await bot_named(bot_id) is None:
            return _error("unknown_bot", f"No bot {bot_id!r} here.", 404)
        found = await summary_of(bot_id)
        if found is None:
            return _error("not_found", "This backend keeps no bot summaries.", 404)
        return _json({"contract": contract.CONTRACT_VERSION, "bot": bot_id, **found})

    pending: set[asyncio.Task] = set()

    async def drain_transcripts(_app: web.Application) -> None:
        if pending:
            await asyncio.gather(*pending)

    app.on_cleanup.append(drain_transcripts)

    async def transcript(request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _error("bad_request", "Body must be JSON.", 400)
        if not isinstance(body, dict):
            return _error("bad_request", "Body must be a JSON object.", 400)
        key = body.get("client_message_id")
        if not (isinstance(key, str) and 1 <= len(key) <= MAX_KEY and all(33 <= ord(c) <= 126 for c in key)):
            return _error("bad_request", f"client_message_id must be 1-{MAX_KEY} visible ASCII characters.", 400)
        lines = body.get("lines")
        if (not isinstance(lines, list) or not 1 <= len(lines) <= MAX_LINES
                or not all(isinstance(l, dict) and l.get("speaker") in SPEAKERS and isinstance(l.get("text"), str)
                           and l["text"].strip() and len(l["text"]) <= MAX_LINE for l in lines)):
            return _error("bad_request", f"lines must be 1-{MAX_LINES} lines, each a speaker "
                          f"({', '.join(SPEAKERS)}) and non-empty text.", 400)
        if await bot_named(contract.RADIO_CONVERSATION) is not None:
            return _error("radio_name_taken", "A bot is called radio, which is Radio's own conversation's key; "
                          "rename that profile.", 409)
        ids = [line_id(key, index) for index in range(MAX_LINES)]
        rows = []
        for index, line in enumerate(lines):
            user = line["speaker"] == "burooj"
            rows.append((ids[index], "user" if user else "assistant", line["text"].strip(),
                         contract.VOICE_TURN if user else contract.LIVE_VOICE))
        # The SQLite worker can finish after the request is cancelled. Keep its
        # publication with it and drain both before the gateway closes the log.
        write = asyncio.create_task(append_and_publish(key, ids, rows))
        pending.add(write)
        write.add_done_callback(pending.discard)
        return await asyncio.shield(write)

    async def append_and_publish(key: str, ids: list[str],
                                 rows: list[tuple[str, str, str, str]]) -> web.Response:
        try:
            duplicate = await hub.log.append_transcript(ids, rows)
        except TranscriptConflict:
            return _error("idempotency_key_conflict", "This id already has different or unconfirmed lines.", 409)
        except (sqlite3.Error, RuntimeError, UnicodeError):
            return _error("history_unavailable", "Radio could not confirm the transcript was saved.", 503)
        if not duplicate:
            for row in rows:
                publish(*row)
        return _json({"appended": True, "duplicate": duplicate, "conversation": contract.RADIO_CONVERSATION,
                      "client_message_id": key, "lines": len(rows)}, 202)

    def publish(message_id: str, role: str, text: str, kind: str) -> None:
        # Already committed. Keep Radio's stream in order without a second write or a push.
        radio = contract.RADIO_CONVERSATION
        data = {"message_id": message_id, "text": text, "kind": kind}
        if role == "user":
            hub.publish(radio, contract.MESSAGE_USER, {**data, "client_message_id": message_id},
                        record=False, notify=False)
            return
        data.update(turn_id=None, role=role)
        hub.publish(radio, contract.MESSAGE_DELTA, {**data, "delta": text}, record=False, notify=False)
        hub.publish(radio, contract.MESSAGE_COMPLETED, data, record=False, notify=False)

    async def tool(request: web.Request) -> web.Response:
        if live is None:
            return _error("live_off", "Live mode isn't set up on this backend.", 503)
        name = request.match_info["name"]
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _error("bad_request", "Body must be JSON.", 400)
        arguments = body.get("arguments", {}) if isinstance(body, dict) else None
        started = clock()
        try:
            result = await live.tools.call(name, arguments)
        except live_tools.ToolUnknown:
            return _error("unknown_tool", f"No read tool {name!r} here.", 404)
        except live_tools.ToolBadArguments as exc:
            return _error("bad_request", str(exc), 400)
        except live_tools.ToolUnavailable as exc:
            livemode.logger.warning("cockpit: live tool %s unavailable (%s, %d ms)", name, exc,
                                    int((clock() - started) * 1000))
            return _error("tool_unavailable", f"{name} couldn't be read just now.", 503)
        livemode.logger.info("cockpit: live tool %s ran (%d ms), no run started", name, int((clock() - started) * 1000))
        return _json({"contract": contract.CONTRACT_VERSION, "tool": name, "result": result},
                     **{"Cache-Control": "no-store"})

    app.router.add_post(f"{base}/live/credential", credential)
    app.router.add_post(f"{base}/live/tools/{{name}}", tool)
    app.router.add_get(f"{base}/bots/{{bot}}/summary", summary)
    app.router.add_post(f"{base}/live/transcript", transcript)
