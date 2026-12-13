"""The contract's HTTP surface: an aiohttp application over a ``Bridge``.

The bridge is whatever hosts the bots. In production it is the Hermes Agent adapter
(``adapter.py``); in the contract tests it is a scripted fake. Nothing here imports Hermes Agent.
"""

from __future__ import annotations

import asyncio
import json
import logging
from typing import Any, Optional, Protocol

from aiohttp import web

from . import contract
from .hub import EventHub
from .keys import DeviceKeyStore

logger = logging.getLogger(__name__)

HEARTBEAT_SECONDS = 15.0
MAX_TEXT_LENGTH = 32_000

DEVICE_KEY = web.RequestKey("cockpit_device", object) if hasattr(web, "RequestKey") else "cockpit_device"


class UnknownBot(LookupError):
    pass


class BotNotRouted(RuntimeError):
    """The bot is served but the gateway has no route that sends this platform's messages to it
    (``gateway.profile_routes``); see plugin/sync-routes.sh."""


class Bridge(Protocol):
    async def list_bots(self) -> list[dict[str, Any]]: ...

    async def send_text(self, bot_id: str, text: str, client_message_id: str,
                        kind: str = contract.DEFAULT_MESSAGE_KIND) -> dict[str, Any]:
        """Hand ``text`` to the bot's conversation as a message of ``kind`` (one of
        ``contract.MESSAGE_KINDS``). Raises UnknownBot. Returns the accepted message's ids;
        everything the bot does next arrives on the event stream."""
        ...


def _json(body: dict[str, Any], status: int = 200) -> web.Response:
    return web.json_response(body, status=status)


def _bearer(request: web.Request) -> Optional[str]:
    header = request.headers.get("Authorization", "")
    scheme, _, token = header.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        return None
    return token.strip()


# Error codes for the HTTP errors aiohttp raises itself, before or around a handler.
_HTTP_ERROR_CODES = {
    400: "bad_request",
    404: "not_found",
    405: "method_not_allowed",
    413: "too_long",
}


def create_app(bridge: Bridge, keys: DeviceKeyStore, hub: EventHub, *, backend_name: str = "hermes-agent",
               heartbeat_seconds: float = HEARTBEAT_SECONDS) -> web.Application:
    @web.middleware
    async def errors(request: web.Request, handler):
        """Every error answers with the contract's JSON body, including the ones aiohttp raises
        (a body over its size limit, an unknown route) and a crash in the bridge."""
        try:
            return await handler(request)
        except web.HTTPException as exc:
            if exc.status < 400:
                raise
            code = _HTTP_ERROR_CODES.get(exc.status, "http_error")
            return _json(contract.error_body(code, exc.reason or code), exc.status)
        except (asyncio.CancelledError, ConnectionResetError):
            raise
        except Exception:
            logger.exception("cockpit: %s %s failed", request.method, request.path)
            return _json(contract.error_body("internal_error", "The backend failed; see its log."), 500)

    @web.middleware
    async def auth(request: web.Request, handler):
        device = keys.verify(_bearer(request))
        if device is None:
            logger.warning("cockpit: refused a request without a valid device key (%s %s)",
                           request.method, request.path)
            return _json(contract.error_body("unauthorized", "A valid device key is required."), 401)
        request[DEVICE_KEY] = device
        return await handler(request)

    app = web.Application(middlewares=[errors, auth])
    base = contract.BASE_PATH

    async def info(_request: web.Request) -> web.Response:
        return _json({"contract": contract.CONTRACT_VERSION, "backend": backend_name, "epoch": hub.epoch})

    async def list_bots(_request: web.Request) -> web.Response:
        bots = await bridge.list_bots()
        return _json({"contract": contract.CONTRACT_VERSION, "bots": bots})

    async def post_message(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _json(contract.error_body("bad_request", "Body must be JSON."), 400)
        if not isinstance(body, dict):
            return _json(contract.error_body("bad_request", "Body must be a JSON object."), 400)
        text = body.get("text")
        if not isinstance(text, str) or not text.strip():
            return _json(contract.error_body("bad_request", "text must be a non-empty string."), 400)
        if len(text) > MAX_TEXT_LENGTH:
            return _json(contract.error_body("too_long", f"text is over {MAX_TEXT_LENGTH} characters."), 413)
        client_message_id = body.get("client_message_id")
        if client_message_id is not None and (not isinstance(client_message_id, str) or not client_message_id.strip()):
            return _json(contract.error_body("bad_request", "client_message_id must be a string."), 400)
        if not client_message_id:
            import uuid
            client_message_id = uuid.uuid4().hex
        kind = body.get("kind", contract.DEFAULT_MESSAGE_KIND)
        if kind not in contract.MESSAGE_KINDS:
            return _json(contract.error_body(
                "bad_request", f"kind must be one of {', '.join(contract.MESSAGE_KINDS)}."), 400)
        try:
            accepted = await bridge.send_text(bot_id, text, client_message_id, kind)
        except UnknownBot:
            return _json(contract.error_body("unknown_bot", f"No bot {bot_id!r} here."), 404)
        except BotNotRouted:
            return _json(contract.error_body(
                "bot_not_routed", f"{bot_id!r} is served but not routed for Radio yet."), 503)
        return _json({"accepted": True, "bot": bot_id, "kind": kind, **accepted}, 202)

    async def events(request: web.Request) -> web.StreamResponse:
        bot_id = request.match_info["bot"]
        known = {b["id"] for b in await bridge.list_bots()}
        if bot_id not in known:
            return _json(contract.error_body("unknown_bot", f"No bot {bot_id!r} here."), 404)
        after_raw = request.query.get("after") or request.headers.get("Last-Event-ID")
        after: Optional[int] = None
        if after_raw:
            try:
                after = max(0, int(after_raw))
            except ValueError:
                return _json(contract.error_body("bad_request", "after must be an integer."), 400)

        response = web.StreamResponse(headers={
            "Content-Type": "text/event-stream",
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
            "X-Cockpit-Epoch": hub.epoch,
        })
        presented = _bearer(request)
        await response.prepare(request)
        await response.write(b": cockpit contract v0\n\n")
        with hub.subscribe(bot_id, after) as subscription:
            try:
                while True:
                    event = await subscription.next(timeout=heartbeat_seconds)
                    # The key is checked again before every event and heartbeat, so revoking it
                    # (a lost phone) ends a stream it already opened, within one heartbeat.
                    if keys.verify(presented) is None:
                        logger.warning("cockpit: closed a %s stream whose device key was revoked", bot_id)
                        break
                    if event is None:
                        await response.write(b": ping\n\n")
                        continue
                    frame = (
                        f"id: {event['seq']}\n"
                        f"event: {event['type']}\n"
                        f"data: {json.dumps(event, separators=(',', ':'))}\n\n"
                    )
                    await response.write(frame.encode("utf-8"))
            except (ConnectionResetError, BrokenPipeError):
                pass  # the client went away; the subscription closes on the way out
            except Exception:
                # The stream has started, so there is no error body to send: end it, and the
                # client reconnects from its last seq.
                logger.exception("cockpit: the %s stream failed", bot_id)
        return response

    app.router.add_get(f"{base}", info)
    app.router.add_get(f"{base}/bots", list_bots)
    app.router.add_post(f"{base}/bots/{{bot}}/messages", post_message)
    app.router.add_get(f"{base}/bots/{{bot}}/events", events)
    return app
