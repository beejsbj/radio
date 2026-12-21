"""The contract's HTTP surface: an aiohttp application over a ``Bridge``.

The bridge is whatever hosts the bots. In production it is the Hermes Agent adapter
(``adapter.py``); in the contract tests it is a scripted fake. Nothing here imports Hermes Agent.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import warnings
from typing import Any, Optional, Protocol
from urllib.parse import quote

from aiohttp import web
from aiohttp.http_exceptions import HttpProcessingError
from aiohttp.multipart import BadContentDispositionHeader, BadContentDispositionParam, BodyPartReader

from pathlib import Path

from . import appbuild, contract, judge as judging
from . import live as livemode, live_routes
from . import feedback as feedback_intake
from .attachments import AttachmentStore, BadUpload, ID_PATTERN, Stored, UploadError, Upload, clean_name
from .botchat import LinkFailed, NoBotChat, Refused  # T-268: Bot Chat outcomes
from .history import DEFAULT_PAGE, MAX_POSITION
from .hub import EventHub, StreamDropped
from .keys import DeviceKeyStore
from . import webpush
from .push import InvalidEndpoint, PushRegistry, validate_endpoint

logger = logging.getLogger(__name__)

HEARTBEAT_SECONDS = 15.0
MAX_TEXT_LENGTH = 32_000
# Same rule as Hermes Agent's runs API for its Idempotency-Key: 1-255 visible ASCII characters.
MAX_KEY_LENGTH = 255
APK_MIME = "application/vnd.android.package-archive"

DEVICE_KEY = web.RequestKey("cockpit_device", object) if hasattr(web, "RequestKey") else "cockpit_device"


class UnknownBot(LookupError):
    pass


class BotNotRouted(RuntimeError):
    """The bot is served but the gateway has no route that sends this platform's messages to it
    (``gateway.profile_routes``); see plugin/sync-routes.sh."""


class NotAccepted(RuntimeError):
    """The gateway returned without taking the message (no handler, an unresolved route). Nothing
    was recorded, so the same message can be sent again."""


class UnknownCard(LookupError):
    """No approval or question with that id is known for that bot (never asked, or asked before the
    backend last started)."""


class CardClosed(RuntimeError):
    """The card can no longer take this answer: it was answered differently, timed out, or its run
    went away."""


class BadAnswer(ValueError):
    """The answer is not one the card offered."""


class NotPermitted(PermissionError):
    """Hermes Agent did not let Radio answer this card (the profile narrows who may answer). The card
    is still waiting, for an answer from someone it does allow."""


class UnknownTurn(LookupError):
    """The backend never ran a turn with that id for that bot (or has restarted since)."""


class StopUnavailable(RuntimeError):
    """The turn is running, but the backend could not signal it (no session to signal, or Hermes Agent's
    adapter call is not there). Nothing was stopped; the turn carries on."""


class Bridge(Protocol):
    async def list_bots(self) -> list[dict[str, Any]]: ...

    async def send_text(self, bot_id: str, text: str, client_message_id: str,
                        kind: str = contract.DEFAULT_MESSAGE_KIND, **extra: Any) -> dict[str, Any]:
        """Hand ``text`` to the bot's conversation as a message of ``kind`` (one of
        ``contract.MESSAGE_KINDS``). A message with attachments (T-223) also passes
        ``attachments=[Stored, ...]``, already kept on disk; the bridge hands them to the bot, echoes
        their ``public()`` form in ``message.user`` and returns it as ``attachments``. Raises UnknownBot. Returns the accepted message's ids;
        everything the bot does next arrives on the event stream. Raises BotNotRouted or
        NotAccepted when the gateway did not take it. The message is recorded (and echoed on the
        stream) only once the gateway has taken it, so a failure here leaves nothing behind."""
        ...

    async def answer_approval(self, bot_id: str, approval_id: str, choice: str) -> dict[str, Any]:
        """Answer an approval card (T-222). Returns the body to send; ``duplicate: True`` when the
        same answer was already given. Raises UnknownCard, CardClosed, BadAnswer or NotPermitted."""
        ...

    async def answer_question(self, bot_id: str, question_id: str, answer: str | list[str]) -> dict[str, Any]:
        """Answer a question card (T-222), like ``answer_approval``; a multi-select question takes a
        list of its choices."""
        ...

    async def stop_turn(self, bot_id: str, turn_id: str) -> dict[str, Any]:
        """Stop the one turn ``turn_id`` of ``bot_id`` (T-301) and nothing else: not the bot's other work, not
        another bot's. Returns ``{"turn_id", "result"}``, ``result`` being ``stopping`` (the running turn was
        signalled) or ``already_finished`` (a no-op). Raises UnknownBot, UnknownTurn or StopUnavailable."""
        ...

    # Optional (T-268): ``bot_chats``, a ``botchat.BotChats``. A bridge without it serves no Bot Chat routes
    # and lists no ``bot_chat`` field.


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


_FORM_FIELDS = ("text", "client_message_id", "kind")
# A text field of a form is a few kilobytes at most (text is capped at 32,000 characters).
_MAX_FIELD_BYTES = 4 * MAX_TEXT_LENGTH + 1024
_SPARE_PARTS = 4


# aiohttp warns about a bad Content-Disposition (an invalid RFC 2231 ``filename*``, a repeated parameter) and the
# warning carries the raw header, file name included, to stderr: the gateway's journal. These two RuntimeWarnings
# come from aiohttp's multipart parser and nothing else, so they are switched off for the process by filters as narrow
# as that. (A request-scoped ``catch_warnings`` can't do it: it swaps process-wide state, and one held across an
# ``await`` makes other requests wait, or restores that state in the wrong order.) A bad header is still refused:
# ``_part_identity`` sees it, with a ``catch_warnings`` that has no ``await`` in it.
_HEADER_WARNINGS = (BadContentDispositionParam, BadContentDispositionHeader)


def silence_header_warnings() -> None:
    """Installs the two filters. Safe to repeat (an identical filter is moved to the front, not added again), and
    run again when an app is built, because anything that wraps code in ``catch_warnings`` (a test run, a library
    importing us inside one) throws away a filter added meanwhile."""
    for category in _HEADER_WARNINGS:
        warnings.filterwarnings("ignore", category=category)


silence_header_warnings()

# How long one read of the form (a part's header, or up to 16 KB of a file) may take before the upload is dropped: a
# phone that has left the network otherwise holds its request open until TCP gives up, hours later. 60 s tolerates a
# link of a few hundred bytes a second.
READ_IDLE_SECONDS = 60.0
# And the whole body (T-251): one read at a time is bounded, but a client sending a few dozen bytes a minute passes every
# one of them. The body gets this long, or Content-Length at this rate if that is more (a 20 MB file at 2 KB/s is
# nearly three hours, which the rate allows and nobody on a phone will ever need).
READ_DEADLINE_SECONDS = 120.0
MIN_BODY_RATE = 2048


class RequestTimeout(UploadError):
    status = 408
    code = "request_timeout"


def _warned(caught) -> bool:
    return any(issubclass(w.category, _HEADER_WARNINGS) for w in caught)


def _part_identity(part) -> tuple[Optional[str], Optional[str]]:
    """The name and file name of a form part. Both reads are synchronous, so the ``catch_warnings`` that sees
    aiohttp's warning here can't be interleaved with another request's; a part that warned is a malformed form."""
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        name, filename = getattr(part, "name", None), getattr(part, "filename", None)
    if _warned(caught):
        raise BadUpload("The attachment form is malformed.")
    return name, filename


async def _within(awaitable, idle: float, until: Optional[float] = None):
    """``awaitable``, unless the client says nothing for ``idle`` seconds or the body's deadline (``until``, on the
    loop's clock) has passed."""
    remaining = idle if until is None else min(idle, until - asyncio.get_running_loop().time())
    if remaining <= 0:
        if asyncio.iscoroutine(awaitable):
            awaitable.close()
        raise RequestTimeout("The upload took too long and was dropped; send it again.")
    try:
        return await asyncio.wait_for(awaitable, remaining)
    except asyncio.TimeoutError:
        raise RequestTimeout("The upload stalled and was dropped; send it again.") from None


@contextlib.contextmanager
def _form_errors():
    """What aiohttp's multipart parser may raise, answered 400 with nothing of the header in the answer or the log. Used
    around the parser's own calls only (T-251): a bug in our code between them must surface as one, not as a quiet 400."""
    try:
        yield
    except (HttpProcessingError, ValueError, LookupError):
        # A part header it can't parse (an invalid or over-long one, too many headers) is an HttpProcessingError or a
        # ValueError; an extended file name in an encoding Python doesn't know is a LookupError, and an empty one an
        # IndexError (a LookupError too). Their text can hold the header, file name included, so it is dropped here.
        raise BadUpload("The attachment form is malformed.") from None
    except RuntimeError as exc:
        # Only the one aiohttp raises for a first part named ``_charset_`` with a value too long to be an encoding name.
        # Any other RuntimeError is not a bad form but a bug, and surfaces as one.
        if "Invalid default charset" not in str(exc):
            raise
        raise BadUpload("The attachment form is malformed.") from None


async def _read_form(request: web.Request, store: AttachmentStore, idle: float = READ_IDLE_SECONDS,
                     deadline: Optional[float] = None) -> tuple[dict[str, Any], list[Upload]]:
    """A message sent as ``multipart/form-data``: its text fields, and each ``attachment`` part. The
    limits are enforced as the bytes arrive, so an oversized file is refused without being buffered.
    Every byte of the body counts against the total, including the parts that are ignored, and so does
    every part, so a form can't be padded out with unknown fields. No single read (a part header, or at most 16 KB of
    a file) may take more than ``idle`` seconds: a client that stalls is dropped (408), one that is merely slow is not.

    A form aiohttp can't parse (a malformed part header, such as a NUL in a file name) is answered 400
    here, with nothing of the header in the answer or the log: the error handler would log its text.

    The whole body has a deadline too (``deadline`` seconds, or Content-Length at ``MIN_BODY_RATE`` if that is longer): a
    client that sends just enough to pass each read is dropped (408) when it runs out."""
    if request.content_length is not None and request.content_length > store.max_total_bytes + 1024 * 1024:
        raise store.too_large()
    try:
        reader = await request.multipart()
    except (ValueError, KeyError) as exc:
        raise BadUpload("Body must be multipart/form-data.") from exc
    fields: dict[str, Any] = {}
    uploads: list[Upload] = []
    total = 0
    parts = 0
    # Room for the files, the form's own fields, and a few the client may add; no more.
    max_parts = store.max_count + len(_FORM_FIELDS) + _SPARE_PARTS
    loop = asyncio.get_running_loop()
    floor = READ_DEADLINE_SECONDS if deadline is None else deadline
    until = loop.time() + max(floor, (request.content_length or 0) / MIN_BODY_RATE)
    try:
        with _form_errors():
            part = await _within(reader.next(), idle, until)
        while part is not None:
            parts += 1
            if parts > max_parts:
                raise BadUpload("The form has too many parts.")
            if not isinstance(part, BodyPartReader):
                # A part that is itself multipart (nested forms): aiohttp hands back a reader for it, not a part.
                raise BadUpload("The attachment form is malformed.")
            with _form_errors():
                name, filename = _part_identity(part)
            if name == "attachment" and filename is not None:
                if len(uploads) >= store.max_count:
                    raise store.too_many()
                data = bytearray()
                while chunk := await _within(part.read_chunk(16384), idle, until):
                    data += chunk
                    total += len(chunk)
                    if len(data) > store.max_bytes or total > store.max_total_bytes:
                        raise store.too_large()
                uploads.append(Upload(clean_name(filename), part.headers.get("Content-Type", ""), bytes(data)))
            elif name in _FORM_FIELDS:
                raw = bytearray()
                while chunk := await _within(part.read_chunk(8192), idle, until):
                    raw += chunk
                    total += len(chunk)
                    if total > store.max_total_bytes:
                        raise store.too_large()
                    if len(raw) > _MAX_FIELD_BYTES:
                        raise BadUpload("A field of the form is too long.")
                fields[name] = raw.decode("utf-8")
            else:
                # Not one of ours: read it only to count it, and throw it away.
                while chunk := await _within(part.read_chunk(16384), idle, until):
                    total += len(chunk)
                    if total > store.max_total_bytes:
                        raise store.too_large()
            with _form_errors():
                part = await _within(reader.next(), idle, until)
    except UnicodeDecodeError as exc:
        raise BadUpload("Text must be UTF-8.") from exc
    return fields, uploads


def create_app(bridge: Bridge, keys: DeviceKeyStore, hub: EventHub, *, backend_name: str = "hermes-agent",
               heartbeat_seconds: float = HEARTBEAT_SECONDS, read_idle_seconds: float = READ_IDLE_SECONDS,
               read_deadline_seconds: Optional[float] = None,
               push: Optional[PushRegistry] = None,
               ntfy_base_url: Optional[str] = None, app_dir: Optional[Path] = None,
               attachments=None, judge: Optional[judging.JudgeChain] = None,
               feedback: Optional[feedback_intake.FeedbackStore] = None,
               live: Optional[livemode.Live] = None) -> web.Application:
    """``app_dir`` is where published Radio builds are kept (appbuild.py); None serves none.
    ``attachments`` keeps what Burooj attaches to a message (attachments.py); None takes none.
    ``judge`` is the judge chain (T-215); None, or a chain that is off, answers ``no_judge``.
    ``feedback`` is the feedback intake's store (T-214); None keeps none.
    ``live`` mints live-voice credentials (T-225); None answers ``live_off``."""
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

    silence_header_warnings()
    app = web.Application(middlewares=[errors, auth])
    base = contract.BASE_PATH
    # (bot, client_message_id) -> (text, done), for sends being handled right now: from the moment a
    # copy claims the key until it has been answered. The durable record of an accepted send is the
    # log row written when its echo is published, which happens only after the gateway has taken the
    # message. A second copy that arrives meanwhile waits for the first to finish, then claims the
    # key itself and looks at the log: the row is there if the first was accepted, and if it wasn't,
    # the second tries for itself.
    in_flight: dict[tuple[str, str], tuple[tuple[str, tuple[str, ...]], "asyncio.Future[None]"]] = {}

    def _conflict() -> web.Response:
        return _json(contract.error_body(
            "idempotency_key_conflict", "client_message_id was already used for a different message."), 409)

    async def _claim(key: tuple[str, str], signature: Any) -> Optional["asyncio.Future[None]"]:
        """Claims the idempotency key for this copy, after waiting out any copy already holding it; None when
        the holder is a different message (409). The slot is claimed in the same step that finds it free:
        nothing awaits between the loop ending and ``in_flight[key] = ...``, so no second copy slips in, and of
        several waiters woken by a failed first attempt exactly one claims it. ``_release`` frees it."""
        while (entry := in_flight.get(key)) is not None:
            first_signature, finished = entry
            if first_signature != signature:
                return None
            await asyncio.wait({finished})
        done: asyncio.Future[None] = asyncio.get_running_loop().create_future()
        in_flight[key] = (signature, done)
        return done

    def _release(key: tuple[str, str], done: "asyncio.Future[None]") -> None:
        in_flight.pop(key, None)
        done.set_result(None)

    async def info(_request: web.Request) -> web.Response:
        body = {"contract": contract.CONTRACT_VERSION, "backend": backend_name, "epoch": hub.epoch,
                "log_id": hub.log.log_id}
        failing = getattr(bridge, "tools_mirror_failing", None)
        if failing is not None:
            body["tools_mirror_failing"] = failing()  # T-245
        return _json(body)

    bot_chats = getattr(bridge, "bot_chats", None)

    async def list_bots(_request: web.Request) -> web.Response:
        bots = await bridge.list_bots()
        if bot_chats is not None:
            # T-268: whether each bot has a Bot Chat now. Hermes Agent makes one on the bot's first delivery
            # or when Burooj opens it in the Desktop or Webapp; Radio never makes one.
            have = await bot_chats.which([b["id"] for b in bots])
            bots = [{**b, "bot_chat": b["id"] in have} for b in bots]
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
        uploads: list[Upload] = []
        types: list[str] = []
        if request.content_type == "multipart/form-data":
            # A message with attachments (T-223): the same fields as the JSON body, as form parts, and
            # each file as an ``attachment`` part.
            if attachments is None:
                return _json(contract.error_body("not_found", "This backend does not take attachments."), 404)
            try:
                body, uploads = await _read_form(request, attachments, read_idle_seconds, read_deadline_seconds)
                types = await asyncio.to_thread(attachments.check, uploads)
            except UploadError as exc:
                return _json(contract.error_body(exc.code, exc.message), exc.status)
            body = {k: v for k, v in body.items() if v != ""}
        else:
            try:
                body = await request.json()
            except (json.JSONDecodeError, UnicodeDecodeError):
                return _json(contract.error_body("bad_request", "Body must be JSON."), 400)
            if not isinstance(body, dict):
                return _json(contract.error_body("bad_request", "Body must be a JSON object."), 400)
        text = body.get("text", "" if uploads else None)
        if not isinstance(text, str) or not (text.strip() or uploads):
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
        if uploads and kind != contract.DEFAULT_MESSAGE_KIND:
            return _json(contract.error_body("bad_request", "Only a text message can carry attachments."), 400)
        key = (bot_id, client_message_id)
        # What makes two copies "the same message": the text and the bytes of each file, in order.
        signature = (text, tuple(u.sha256 for u in uploads))
        # client_message_id is the idempotency key: a retry of a message the bot already has is
        # answered like the original and not sent again (Hermes Agent's runs API does the same with
        # Idempotency-Key). The same key with other text is a mistake worth saying.
        #
        # The claim (``_claim``) holds while the log is read and the bridge is working.
        done = await _claim(key, signature)
        if done is None:
            return _conflict()
        stored: list[Stored] = []
        accepted: Optional[dict[str, Any]] = None
        try:
            if supplied_key:
                earlier = await hub.log.user_message(bot_id, client_message_id)
                if earlier is not None:
                    if earlier["text"] != text or tuple(a.get("sha256") for a in earlier["attachments"]) != signature[1]:
                        return _conflict()
                    # The duplicate answers as the original was accepted, kind included: the retry's kind is not used.
                    return _json({"accepted": True, "bot": bot_id, "kind": earlier["kind"], "duplicate": True,
                                  "client_message_id": client_message_id, "message_id": client_message_id,
                                  **({"attachments": earlier["attachments"]} if earlier["attachments"] else {})}, 202)
            if uploads:
                stored = await asyncio.to_thread(attachments.save, bot_id, uploads, types)
                accepted = await bridge.send_text(bot_id, text, client_message_id, kind, attachments=stored)
            else:
                accepted = await bridge.send_text(bot_id, text, client_message_id, kind)
        except UnknownBot:
            return _json(contract.error_body("unknown_bot", f"No bot {bot_id!r} here."), 404)
        except BotNotRouted:
            return _json(contract.error_body(
                "bot_not_routed", f"{bot_id!r} is served but not routed for Radio yet."), 503)
        except NotAccepted:
            return _json(contract.error_body(
                "not_accepted", "The gateway did not take the message; send it again."), 503)
        except UploadError as exc:
            # The backend took the files but the bot's side refused one (the adapter's check).
            return _json(contract.error_body(exc.code, exc.message), exc.status)
        finally:
            if stored and accepted is None:
                # Never delivered, so nothing may be kept of it.
                await asyncio.shield(asyncio.to_thread(attachments.discard, stored))
            _release(key, done)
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

    def _no_build() -> web.Response:
        return _json(contract.error_body("no_app_build", "No Radio build has been published here yet."), 404)

    async def app_latest(_request: web.Request) -> web.Response:
        found = appbuild.servable(app_dir)
        if found is None:
            return _no_build()
        return _json({"contract": contract.CONTRACT_VERSION, **found[0]})

    async def app_apk(_request: web.Request) -> web.StreamResponse:
        found = appbuild.servable(app_dir)
        if found is None:
            return _no_build()
        return web.FileResponse(found[1], headers={"Content-Type": APK_MIME,
                                                   "X-Cockpit-Apk-Sha256": found[0]["sha256"]})

    async def attachment(request: web.Request) -> web.StreamResponse:
        """The bytes of an attachment, to the device that may read this bot's conversation."""
        found = None
        if attachments is not None:
            found = await asyncio.to_thread(attachments.find, request.match_info["bot"], request.match_info["attachment"])
        if found is None:
            return _json(contract.error_body("not_found", "That attachment isn't kept here (any more)."), 404)
        path, note = found
        name = str(note.get("name") or "attachment")
        return web.FileResponse(path, headers={
            "Content-Type": str(note.get("type") or "application/octet-stream"),
            "Content-Disposition": "attachment; filename*=UTF-8''" + quote(name, safe=""),
            "Cache-Control": "private, no-store",
            "X-Content-Type-Options": "nosniff",
        })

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

        with hub.subscribe(bot_id, after) as subscription:
            return await _stream(request, subscription, bot_id)

    async def _stream(request: web.Request, subscription, label: str,
                      bot_chat_of: Optional[str] = None) -> web.StreamResponse:
        """``bot_chat_of`` names the bot whose Bot Chat this stream is: a bounded stream, which ends with
        ``stream.resync`` when it can't serve its reader in order."""
        response = web.StreamResponse(headers={
            "Content-Type": "text/event-stream",
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
            "X-Cockpit-Epoch": hub.epoch,
        })
        if bot_chat_of is None and subscription.live_after is not None:
            response.headers["X-Cockpit-After"] = str(subscription.live_after)
        elif bot_chat_of is None:
            response.headers["X-Cockpit-Replay"] = "gap" if subscription.replay_gap else "complete"
        presented = _bearer(request)
        await response.prepare(request)
        await response.write(b": cockpit contract v0\n\n")
        try:
            while True:
                event = await subscription.next(timeout=heartbeat_seconds)
                # The key is checked again before every event and heartbeat, so revoking it
                # (a lost phone) ends a stream it already opened, within one heartbeat.
                if keys.verify(presented) is None:
                    logger.warning("cockpit: closed a %s stream whose device key was revoked", label)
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
        except StreamDropped:
            # Too far behind for the buffer: tell this client alone to resync from history. No ``id:``, so a
            # reconnect can't resume from it.
            if bot_chat_of is not None:
                resync = contract.envelope(subscription.last, contract.STREAM_RESYNC, bot_chat_of, {},
                                           conversation=contract.BOT_CHAT)
                try:
                    await response.write(f"event: {resync['type']}\ndata: {json.dumps(resync, separators=(',', ':'))}\n\n"
                                         .encode("utf-8"))
                except (ConnectionResetError, BrokenPipeError):
                    pass
        except Exception:
            # The stream has started, so there is no error body to send: end it, and the
            # client reconnects from its last seq.
            logger.exception("cockpit: the %s stream failed", label)
        return response

    # Bot Chat (T-268, ADR 0006) ------------------------------------------------------------------

    def _no_bot_chat(bot_id: str) -> web.Response:
        return _json(contract.error_body(
            "no_bot_chat", f"{bot_id!r} has no Bot Chat here. Hermes Agent makes one; Radio never does."), 404)

    def _unknown_bot(bot_id: str) -> web.Response:
        return _json(contract.error_body("unknown_bot", f"No bot {bot_id!r} here."), 404)

    async def bot_chat_history(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        try:
            before_raw = request.query.get("before")
            before = int(before_raw) if before_raw else None
            limit = int(request.query.get("limit", DEFAULT_PAGE))
            if limit < 1 or (before is not None and not 1 <= before <= MAX_POSITION):
                raise ValueError("before or limit")
        except ValueError:
            return _json(contract.error_body("bad_request", "before and limit must be positive integers."), 400)
        try:
            page = await bot_chats.history(bot_id, before=before, limit=limit)
        except UnknownBot:
            return _unknown_bot(bot_id)
        except NoBotChat:
            return _no_bot_chat(bot_id)
        except LinkFailed:
            return _json(contract.error_body(
                "bot_chat_unreachable", "Hermes Agent's gateway didn't answer for this Bot Chat; try again."), 503)
        return _json({"contract": contract.CONTRACT_VERSION, "bot": bot_id, "conversation": contract.BOT_CHAT,
                      "epoch": hub.epoch, **page})

    async def post_bot_chat_message(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _json(contract.error_body("bad_request", "Body must be JSON; a Bot Chat takes text only."), 400)
        if not isinstance(body, dict):
            return _json(contract.error_body("bad_request", "Body must be a JSON object."), 400)
        text = body.get("text")
        if not isinstance(text, str) or not text.strip():
            return _json(contract.error_body("bad_request", "text must be a non-empty string."), 400)
        if len(text) > MAX_TEXT_LENGTH:
            return _json(contract.error_body("too_long", f"text is over {MAX_TEXT_LENGTH} characters."), 413)
        if body.get("kind", contract.DEFAULT_MESSAGE_KIND) != contract.DEFAULT_MESSAGE_KIND:
            return _json(contract.error_body("bad_request", "A Bot Chat takes text messages only."), 400)
        client_message_id = body.get("client_message_id")
        if client_message_id is not None and not _valid_key(client_message_id):
            return _json(contract.error_body(
                "bad_request", f"client_message_id must be 1-{MAX_KEY_LENGTH} visible ASCII characters."), 400)
        supplied_key = bool(client_message_id)
        if not supplied_key:
            import uuid
            client_message_id = uuid.uuid4().hex
        # The same claim and the same durable check as a Radio message (T-267), under the Bot Chat's own key, so
        # an id used in both conversations is two messages.
        stream = contract.stream_key(bot_id, contract.BOT_CHAT)
        key = (stream, client_message_id)
        done = await _claim(key, (text, ()))
        if done is None:
            return _conflict()
        try:
            if supplied_key:
                earlier = await hub.log.user_message(stream, client_message_id)
                if earlier is not None:
                    if earlier["text"] != text:
                        return _conflict()
                    return _json({"accepted": True, "bot": bot_id, "conversation": contract.BOT_CHAT,
                                  "kind": contract.DEFAULT_MESSAGE_KIND, "duplicate": True,
                                  "client_message_id": client_message_id, "message_id": client_message_id}, 202)
            accepted = await bot_chats.send(bot_id, text, client_message_id)
        except UnknownBot:
            return _unknown_bot(bot_id)
        except NoBotChat:
            return _no_bot_chat(bot_id)
        except Refused as exc:
            # For good: the same message gets the same answer, so a client must not send it again. The
            # traceback is safe to log: a refusal carries only the gateway's bounded reason code.
            logger.warning("cockpit: Hermes Agent refused a message into %s's Bot Chat (%s)", bot_id, exc.reason,
                           exc_info=exc)
            if exc.reason == "admission_conflict":
                return _conflict()
            return _json(contract.error_body(
                "bot_chat_refused", f"Hermes Agent refused this message ({exc.reason}); sending it again won't help."),
                422)
        except LinkFailed:
            # Not now (unreachable, draining, busy). The gateway's own key (``submission_id``) makes a retry with
            # the same id the same admission.
            return _json(contract.error_body(
                "not_accepted", "The gateway did not take the message; send it again."), 503)
        finally:
            _release(key, done)
        return _json({"accepted": True, "bot": bot_id, "conversation": contract.BOT_CHAT,
                      "kind": contract.DEFAULT_MESSAGE_KIND, **accepted}, 202)

    async def bot_chat_events(request: web.Request) -> web.StreamResponse:
        bot_id = request.match_info["bot"]
        known = {b["id"] for b in await bridge.list_bots()}
        if bot_id not in known:
            return _unknown_bot(bot_id)
        if bot_id not in await bot_chats.which([bot_id]):
            return _no_bot_chat(bot_id)
        after_raw = request.query.get("after") or request.headers.get("Last-Event-ID")
        after: Optional[int] = None
        if after_raw:
            try:
                after = max(0, int(after_raw))
            except ValueError:
                return _json(contract.error_body("bad_request", "after must be an integer."), 400)
        try:
            async with bot_chats.subscribe(bot_id, after) as subscription:
                return await _stream(request, subscription, f"{bot_id} Bot Chat", bot_chat_of=bot_id)
        except LinkFailed:
            # Raised only before the stream starts: the watcher couldn't read the session in time.
            return _json(contract.error_body(
                "bot_chat_unreachable", "Hermes Agent's gateway didn't answer for this Bot Chat; try again."), 503)

    async def answer_card(request: web.Request, kind: str) -> web.Response:
        bot_id = request.match_info["bot"]
        card_id = request.match_info["card"]
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _json(contract.error_body("bad_request", "Body must be JSON."), 400)
        field = "choice" if kind == "approval" else "answer"
        value: Any = body.get(field) if isinstance(body, dict) else None
        if kind == "question" and isinstance(body, dict) and "answers" in body:
            # A multi-select question's answer: several of its choices at once.
            field, value = "answers", body["answers"]
            if (not isinstance(value, list) or not value or len(value) > 100
                    or not all(isinstance(v, str) and v.strip() and len(v) <= MAX_TEXT_LENGTH for v in value)):
                return _json(contract.error_body("bad_request", "answers must be a non-empty list of strings."), 400)
        elif not isinstance(value, str) or not value.strip() or len(value) > MAX_TEXT_LENGTH:
            return _json(contract.error_body("bad_request", f"{field} must be a non-empty string."), 400)
        try:
            if kind == "approval":
                answered = await bridge.answer_approval(bot_id, card_id, value)
            else:
                answered = await bridge.answer_question(bot_id, card_id, value)
        except UnknownCard:
            return _json(contract.error_body("unknown_card", f"No {kind} {card_id!r} is waiting here."), 404)
        except CardClosed:
            return _json(contract.error_body(
                "card_closed", f"That {kind} was already answered, or it has expired."), 409)
        except BadAnswer:
            return _json(contract.error_body("bad_request", f"That {field} isn't one the {kind} offered."), 400)
        except NotPermitted:
            return _json(contract.error_body(
                "not_permitted", f"Hermes Agent doesn't take answers to this {kind} from Radio. It is still waiting."), 403)
        return _json({"answered": True, "bot": bot_id, **answered})

    async def answer_approval(request: web.Request) -> web.Response:
        return await answer_card(request, "approval")

    async def answer_question(request: web.Request) -> web.Response:
        return await answer_card(request, "question")

    async def stop_turn(request: web.Request) -> web.Response:
        bot_id = request.match_info["bot"]
        turn_id = request.match_info["turn"]
        try:
            stopped = await bridge.stop_turn(bot_id, turn_id)
        except UnknownBot:
            return _unknown_bot(bot_id)
        except UnknownTurn:
            return _json(contract.error_body("unknown_turn", f"No turn {turn_id!r} of {bot_id!r} is known here."), 404)
        except StopUnavailable:
            return _json(contract.error_body(
                "stop_unavailable", "The turn is running but could not be signalled; it carries on."), 503)
        return _json(stopped)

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

    async def judge_addressed(request: web.Request) -> web.Response:
        """Was this line meant for a bot, and which one (T-215)? The transcript is never logged."""
        try:
            body = await request.json()
        except (json.JSONDecodeError, UnicodeDecodeError):
            return _json(contract.error_body("bad_request", "Body must be JSON."), 400)
        if not isinstance(body, dict):
            return _json(contract.error_body("bad_request", "Body must be a JSON object."), 400)
        transcript = body.get("transcript")
        current = body.get("current_bot")
        if not isinstance(transcript, str) or not transcript.strip():
            return _json(contract.error_body("bad_request", "transcript must be a non-empty string."), 400)
        if len(transcript) > judging.MAX_TRANSCRIPT:
            return _json(contract.error_body("too_long", f"transcript is over {judging.MAX_TRANSCRIPT} characters."), 413)
        if not isinstance(current, str) or not current:
            return _json(contract.error_body("bad_request", "current_bot must be a bot id."), 400)
        # The chain off answers before any work, Hermes Agent's bot list included (Haiku review 4).
        if judge is None or not judge.on:
            return _json(contract.error_body("no_judge", "The judge chain is off here: judge on the phone."), 503)
        deadline = asyncio.get_running_loop().time() + judge.budget
        try:
            async with asyncio.timeout_at(deadline):
                bots = await bridge.list_bots()
        except asyncio.TimeoutError:
            logger.warning("cockpit: judge bot lookup timed out")
            return _json(contract.error_body("judge_failed", "The judge could not read the bot list in time: try again."), 503)
        if current not in {b["id"] for b in bots}:
            return _json(contract.error_body("unknown_bot", f"No bot {current!r} here."), 404)
        try:
            verdict = await judge.addressed(transcript.strip(), current, bots, deadline=deadline)
        except judging.NoJudge as no_judge:
            # T-312: a chain that failed this time is not one that is off. The phone holds a line it can't place
            # while the judge fails, and asks again next line; once told the chain is off, it stops asking.
            if no_judge.reason == "failed":
                message = ("The judge ran out of time: try again." if any(a["error"] == "NO_TIME" for a in no_judge.attempts)
                           else "Every judge provider failed: try again.")
                return _json(contract.error_body("judge_failed", message), 503)
            return _json(contract.error_body("no_judge", "The judge chain is off here: judge on the phone."), 503)
        return _json({"contract": contract.CONTRACT_VERSION, "question": "addressed",
                      "addressed_to_bot": verdict.addressed_to_bot, "bot": verdict.bot,
                      "confidence": verdict.confidence, "provider": verdict.provider, "ms": verdict.ms,
                      "attempts": verdict.attempts})

    app.router.add_post(f"{base}/judge/addressed", judge_addressed)
    app.router.add_put(f"{base}/push", register_push)
    app.router.add_delete(f"{base}/push", unregister_push)
    app.router.add_get(f"{base}", info)
    app.router.add_get(f"{base}/bots", list_bots)
    app.router.add_post(f"{base}/bots/{{bot}}/messages", post_message)
    app.router.add_get(f"{base}/bots/{{bot}}/events", events)
    app.router.add_get(f"{base}/bots/{{bot}}/history", history)
    app.router.add_post(f"{base}/bots/{{bot}}/approvals/{{card}}", answer_approval)
    app.router.add_post(f"{base}/bots/{{bot}}/questions/{{card}}", answer_question)
    app.router.add_post(f"{base}/bots/{{bot}}/turns/{{turn}}/stop", stop_turn)
    app.router.add_get(f"{base}/bots/{{bot}}/face", face)
    app.router.add_get(f"{base}/bots/{{bot}}/attachments/{{attachment}}", attachment)
    if bot_chats is not None:
        app.router.add_get(f"{base}/bots/{{bot}}/bot-chat/history", bot_chat_history)
        app.router.add_get(f"{base}/bots/{{bot}}/bot-chat/events", bot_chat_events)
        app.router.add_post(f"{base}/bots/{{bot}}/bot-chat/messages", post_bot_chat_message)
    app.router.add_get(f"{base}/app/latest", app_latest)
    app.router.add_get(f"{base}/app/apk", app_apk)
    # T-214's feedback intake lives in its own module (feedback.py).
    feedback_intake.add_routes(app, feedback, DEVICE_KEY)
    # T-225's live mode: the credential, the memory summary and the transcript append (live_routes.py).
    live_routes.add_routes(app, base, bridge, hub, live, UnknownBot, DEVICE_KEY)
    return app
