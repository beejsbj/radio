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
from .history import DEFAULT_PAGE, MAX_POSITION
from .hub import EventHub
from .keys import DeviceKeyStore
from . import webpush
from .push import InvalidEndpoint, PushRegistry, validate_endpoint

logger = logging.getLogger(__name__)

HEARTBEAT_SECONDS = 15.0
MAX_TEXT_LENGTH = 32_000
# Same rule as Hermes Agent's runs API for its Idempotency-Key: 1-255 visible ASCII characters.
MAX_KEY_LENGTH = 255

DEVICE_KEY = web.RequestKey("cockpit_device", object) if hasattr(web, "RequestKey") else "cockpit_device"


class UnknownBot(LookupError):
    pass


class BotNotRouted(RuntimeError):
    """The bot is served but the gateway has no route that sends this platform's messages to it
    (``gateway.profile_routes``); see plugin/sync-routes.sh."""


class NotAccepted(RuntimeError):
    """The gateway returned without taking the message (no handler, an unresolved route). Nothing
    was recorded, so the same message can be sent again."""


class Bridge(Protocol):
    async def list_bots(self) -> list[dict[str, Any]]: ...

    async def send_text(self, bot_id: str, text: str, client_message_id: str,
                        kind: str = contract.DEFAULT_MESSAGE_KIND) -> dict[str, Any]:
        """Hand ``text`` to the bot's conversation as a message of ``kind`` (one of
        ``contract.MESSAGE_KINDS``). Raises UnknownBot. Returns the accepted message's ids;
        everything the bot does next arrives on the event stream. Raises BotNotRouted or
        NotAccepted when the gateway did not take it. The message is recorded (and echoed on the
        stream) only once the gateway has taken it, so a failure here leaves nothing behind."""
        ...


def _json(body: dict[str, Any], status: int = 200) -> web.Response:
    return web.json_response(body, status=status)


def _valid_key(value: Any) -> bool:
    return (isinstance(value, str) and 1 <= len(value) <= MAX_KEY_LENGTH
            and all(33 <= ord(ch) <= 126 for ch in value))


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
               heartbeat_seconds: float = HEARTBEAT_SECONDS, push: Optional[PushRegistry] = None,
               ntfy_base_url: Optional[str] = None) -> web.Application:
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
    # (bot, client_message_id) -> (text, done), for sends being handled right now: from the moment a
    # copy claims the key until it has been answered. The durable record of an accepted send is the
    # log row written when its echo is published, which happens only after the gateway has taken the
    # message. A second copy that arrives meanwhile waits for the first to finish, then claims the
    # key itself and looks at the log: the row is there if the first was accepted, and if it wasn't,
    # the second tries for itself.
    in_flight: dict[tuple[str, str], tuple[str, "asyncio.Future[None]"]] = {}

    def _conflict() -> web.Response:
        return _json(contract.error_body(
            "idempotency_key_conflict", "client_message_id was already used for a different message."), 409)

    async def info(_request: web.Request) -> web.Response:
        return _json({"contract": contract.CONTRACT_VERSION, "backend": backend_name, "epoch": hub.epoch})

    async def list_bots(_request: web.Request) -> web.Response:
        bots = await bridge.list_bots()
        return _json({"contract": contract.CONTRACT_VERSION, "bots": bots})

    async def face(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        load = getattr(bridge, "face", None)
        found = await load(bot_id) if load is not None else None
        if found is None:
            return _json(contract.error_body("not_found", f"No face for {bot_id!r}."), 404)
        body, content_type = found
        return web.Response(body=body, content_type=content_type, headers={"Cache-Control": "private, max-age=3600"})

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
        if client_message_id is not None and not _valid_key(client_message_id):
            return _json(contract.error_body(
                "bad_request", f"client_message_id must be 1-{MAX_KEY_LENGTH} visible ASCII characters."), 400)
        supplied_key = bool(client_message_id)
        if not supplied_key:
            import uuid
            client_message_id = uuid.uuid4().hex
        kind = body.get("kind", contract.DEFAULT_MESSAGE_KIND)
        if kind not in contract.MESSAGE_KINDS:
            return _json(contract.error_body(
                "bad_request", f"kind must be one of {', '.join(contract.MESSAGE_KINDS)}."), 400)
        key = (bot_id, client_message_id)
        # client_message_id is the idempotency key: a retry of a message the bot already has is
        # answered like the original and not sent again (Hermes Agent's runs API does the same with
        # Idempotency-Key). The same key with other text is a mistake worth saying.
        #
        # The slot is claimed in the same step that finds it free: nothing awaits between the loop
        # below ending and ``in_flight[key] = ...``, so no second copy can slip in while the log is
        # read or the bridge is working. A copy that finds the slot taken waits for its holder, then
        # looks again, so of several waiters woken by a failed first attempt exactly one claims the slot.
        while (entry := in_flight.get(key)) is not None:
            first_text, finished = entry
            if first_text != text:
                return _conflict()
            await asyncio.wait({finished})
        done: asyncio.Future[None] = asyncio.get_running_loop().create_future()
        in_flight[key] = (text, done)
        try:
            if supplied_key:
                earlier = await hub.log.user_message(bot_id, client_message_id)
                if earlier is not None:
                    if earlier["text"] != text:
                        return _conflict()
                    # The duplicate answers as the original was accepted, kind included: the retry's kind is not used.
                    return _json({"accepted": True, "bot": bot_id, "kind": earlier["kind"], "duplicate": True,
                                  "client_message_id": client_message_id, "message_id": client_message_id}, 202)
            accepted = await bridge.send_text(bot_id, text, client_message_id, kind)
        except UnknownBot:
            return _json(contract.error_body("unknown_bot", f"No bot {bot_id!r} here."), 404)
        except BotNotRouted:
            return _json(contract.error_body(
                "bot_not_routed", f"{bot_id!r} is served but not routed for Radio yet."), 503)
        except NotAccepted:
            return _json(contract.error_body(
                "not_accepted", "The gateway did not take the message; send it again."), 503)
        finally:
            in_flight.pop(key, None)
            done.set_result(None)
        return _json({"accepted": True, "bot": bot_id, "kind": kind, **accepted}, 202)

    async def history(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        known = {b["id"] for b in await bridge.list_bots()}
        if bot_id not in known:
            return _json(contract.error_body("unknown_bot", f"No bot {bot_id!r} here."), 404)
        try:
            before_raw = request.query.get("before")
            before = int(before_raw) if before_raw else None
            limit = int(request.query.get("limit", DEFAULT_PAGE))
            if limit < 1 or (before is not None and not 1 <= before <= MAX_POSITION):
                raise ValueError("before or limit")
        except ValueError:
            return _json(contract.error_body("bad_request", "before and limit must be positive integers."), 400)
        page = await hub.log.page(bot_id, before=before, limit=limit)
        return _json({"contract": contract.CONTRACT_VERSION, "bot": bot_id, "epoch": hub.epoch, **page})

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

    async def register_push(request: web.Request) -> web.Response:
        if push is None or not ntfy_base_url:
            return _json(contract.error_body("not_found", "This backend does not publish pushes."), 404)
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _json(contract.error_body("bad_request", "Body must be JSON."), 400)
        if not isinstance(body, dict):
            return _json(contract.error_body("bad_request", "Body must be a JSON object."), 400)
        try:
            endpoint = validate_endpoint(body.get("endpoint"), ntfy_base_url)
            webpush.check_keys(body.get("p256dh"), body.get("auth"))
        except (InvalidEndpoint, webpush.InvalidKeys) as exc:
            return _json(contract.error_body("bad_request", str(exc)), 400)
        device = request[DEVICE_KEY]
        # The key was checked when the request arrived, but the body can take its time. If the key
        # was revoked or replaced meanwhile, this is the old phone: it must not write over the new
        # one's registration.
        if not keys.key_active(device.device_id, device.key_sha256):
            logger.warning("cockpit: refused a push registration from a key that was revoked while the request was in flight (%s)",
                           device.device_id)
            return _json(contract.error_body("unauthorized", "A valid device key is required."), 401)
        push.register(device.device_id, endpoint, body["p256dh"], body["auth"], device.key_sha256)
        return _json({"registered": True})

    async def unregister_push(request: web.Request) -> web.Response:
        if push is None:
            return _json(contract.error_body("not_found", "This backend does not publish pushes."), 404)
        push.unregister(request[DEVICE_KEY].device_id)
        return _json({"registered": False})

    app.router.add_put(f"{base}/push", register_push)
    app.router.add_delete(f"{base}/push", unregister_push)
    app.router.add_get(f"{base}", info)
    app.router.add_get(f"{base}/bots", list_bots)
    app.router.add_post(f"{base}/bots/{{bot}}/messages", post_message)
    app.router.add_get(f"{base}/bots/{{bot}}/events", events)
    app.router.add_get(f"{base}/bots/{{bot}}/history", history)
    app.router.add_get(f"{base}/bots/{{bot}}/face", face)
    return app
