"""Live mode's routes (T-225), kept out of server.py: the credential, the memory summary, the transcript append.

- ``POST /cockpit/v0/live/credential``: a short-lived credential for one live call. The provider's key stays here.
- ``GET /cockpit/v0/bots/{bot}/memory``: what the bot's memory holds, capped. Read-only: the path has no
  other method, and nothing behind it writes.
- ``POST /cockpit/v0/bots/{bot}/transcript``: a stretch of a live call (Burooj's lines and the live voice's)
  added to the bot's conversation, in Radio's history and in the bot's Hermes Agent session, **without starting
  a run** (ADR 0004's consequence for story 22; ADR 0002: the live voice never starts one).

Every body here is data the phone or the provider made: none of it is logged.
"""

from __future__ import annotations

import asyncio
import json
from typing import Any, Optional

from aiohttp import web

from . import contract
from . import live as livemode

MAX_LINES = 20
MAX_LINE = 32_000
MAX_KEY = 200  # leaves room for the ".<n>" each line's id adds, inside the contract's 255
SPEAKERS = ("burooj", "live_voice")


class BotBusy(RuntimeError):
    """The bot is running a turn: its session can't take lines in the middle of one. Try again after it."""


def _json(body: dict[str, Any], status: int = 200, **headers: str) -> web.Response:
    return web.json_response(body, status=status, headers=headers or None)


def _error(code: str, message: str, status: int, **extra: Any) -> web.Response:
    body = contract.error_body(code, message)
    body["error"].update(extra)
    return _json(body, status)


def line_id(client_message_id: str, index: int) -> str:
    return f"{client_message_id}.{index}"


def add_routes(app: web.Application, base: str, bridge: Any, hub: Any, live: Optional[livemode.Live],
               unknown_bot: type[Exception], not_routed: type[Exception]) -> None:
    in_flight: dict[tuple[str, str], asyncio.Lock] = {}

    async def bot_named(bot_id: str) -> Optional[dict[str, Any]]:
        return next((b for b in await bridge.list_bots() if b["id"] == bot_id), None)

    async def memory_of(bot_id: str) -> Optional[dict[str, Any]]:
        read = getattr(bridge, "memory_summary", None)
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
        try:
            minted = await live.mint(bot_id, bot["name"], memory_of)
        except livemode.LiveOff:
            return _error("live_off", "Live mode isn't set up on this backend: use direct mode.", 503)
        except livemode.LiveRefused as exc:
            return _error("live_refused", f"The live voice's provider refused ({exc.reason}): use direct mode.",
                          503, reason=exc.reason)
        # A credential is a secret while it lasts: never cached on the way.
        return _json(minted, **{"Cache-Control": "no-store"})

    async def memory(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        if await bot_named(bot_id) is None:
            return _error("unknown_bot", f"No bot {bot_id!r} here.", 404)
        found = await memory_of(bot_id)
        if found is None:
            return _error("not_found", "This backend keeps no memory summaries.", 404)
        return _json({"contract": contract.CONTRACT_VERSION, "bot": bot_id, **found})

    async def transcript(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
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
        lines = [{"speaker": l["speaker"], "text": l["text"].strip()} for l in lines]
        if await bot_named(bot_id) is None:
            return _error("unknown_bot", f"No bot {bot_id!r} here.", 404)
        lock = in_flight.setdefault((bot_id, key), asyncio.Lock())
        async with lock:
            # Durable: the last line's row is written last, so it says the whole append was made.
            if await hub.log.has_message(bot_id, line_id(key, len(lines) - 1)):
                return _json({"appended": True, "duplicate": True, "bot": bot_id, "client_message_id": key,
                              "lines": len(lines)}, 202)
            try:
                await bridge.append_transcript(bot_id, lines, key)
            except unknown_bot:
                return _error("unknown_bot", f"No bot {bot_id!r} here.", 404)
            except BotBusy:
                return _error("bot_busy", "The bot is running a turn; append after it.", 409)
            except not_routed:
                return _error("bot_not_routed", f"{bot_id!r} has no route for Radio; see plugin/sync-routes.sh.", 503)
            # Then Radio's history and stream, in order, with no push: Burooj is on the call.
            for index, line in enumerate(lines):
                publish(bot_id, key, index, line)
        in_flight.pop((bot_id, key), None)
        return _json({"appended": True, "duplicate": False, "bot": bot_id, "client_message_id": key,
                      "lines": len(lines)}, 202)

    def publish(bot_id: str, key: str, index: int, line: dict[str, str]) -> None:
        message_id = line_id(key, index)
        if line["speaker"] == "burooj":
            hub.publish(bot_id, contract.MESSAGE_USER, {
                "message_id": message_id, "client_message_id": message_id, "text": line["text"],
                "kind": contract.VOICE_TURN}, notify=False)
            return
        data = {"message_id": message_id, "turn_id": None, "role": "assistant", "text": line["text"],
                "kind": contract.LIVE_VOICE}
        hub.publish(bot_id, contract.MESSAGE_DELTA, {**data, "delta": line["text"]}, notify=False)
        hub.publish(bot_id, contract.MESSAGE_COMPLETED, data, notify=False)

    app.router.add_post(f"{base}/live/credential", credential)
    app.router.add_get(f"{base}/bots/{{bot}}/memory", memory)
    app.router.add_post(f"{base}/bots/{{bot}}/transcript", transcript)
