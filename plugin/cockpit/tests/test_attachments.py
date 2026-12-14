"""Attachment upload over HTTP (T-223), against a scripted bridge (no Hermes Agent needed): who may
upload, what size and type are accepted, what is kept and for how long, that a retry is idempotent,
and that nothing about a file reaches the log."""

from __future__ import annotations

import asyncio
import itertools
import json
import logging
import os
import stat
import time
from pathlib import Path

import pytest
from aiohttp import FormData
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract
from cockpit.attachments import AttachmentStore, MAX_ATTACHMENTS, MAX_ATTACHMENT_BYTES
from cockpit.history import MessageLog
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import UnknownBot, create_app

from .conftest import FIXED_EPOCH, FIXED_LOG_ID, check_fixture, fixed_clock, run

BOTS = [contract.bot("otto", "Otto", is_default=True), contract.bot("rose", "Rose")]

# The smallest real files of each kind. A client's declared type is not trusted: the bytes decide.
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00\x00\x00\rIHDR" + b"\x00" * 40
JPEG = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00" + b"\x00" * 40
GIF = b"GIF89a" + b"\x00" * 40
WEBP = b"RIFF\x24\x00\x00\x00WEBPVP8 " + b"\x00" * 40
PDF = b"%PDF-1.7\n1 0 obj\n<<>>\nendobj\n%%EOF\n"
TEXT = "Shopping: oat milk, tahini\n".encode()
SECRET_NAME = "tax-return-2026-SECRET.pdf"
SECRET_BODY = b"%PDF-1.7\nvery-private-body-marker\n%%EOF\n"


class AttachmentBridge:
    """What the adapter does for a message with attachments, minus Hermes Agent: take it, echo it."""

    def __init__(self, hub: EventHub):
        self.hub = hub
        self.sent: list[dict] = []

    async def list_bots(self):
        return BOTS

    async def send_text(self, bot_id, text, client_message_id, kind="text", attachments=None):
        if bot_id not in {b["id"] for b in BOTS}:
            raise UnknownBot(bot_id)
        stored = list(attachments or [])
        self.sent.append({"bot": bot_id, "text": text, "id": client_message_id, "kind": kind,
                          "attachments": [(a.name, a.type, a.path.read_bytes()) for a in stored]})
        data = {"message_id": client_message_id, "client_message_id": client_message_id, "text": text, "kind": kind}
        if stored:
            data["attachments"] = [a.public() for a in stored]
        self.hub.publish(bot_id, contract.MESSAGE_USER, data)
        return {"client_message_id": client_message_id, "message_id": client_message_id,
                **({"attachments": [a.public() for a in stored]} if stored else {})}


def _setup(tmp_path, read_idle_seconds=None, **store_args):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH, log=MessageLog(":memory:", log_id=FIXED_LOG_ID))
    bridge = AttachmentBridge(hub)
    counter = itertools.count(1)
    store = AttachmentStore(tmp_path / "uploads", new_id=lambda: f"a_{next(counter):012d}", **store_args)
    app = create_app(bridge, keys, hub, attachments=store,
                     **({} if read_idle_seconds is None else {"read_idle_seconds": read_idle_seconds}))
    return app, key, hub, bridge, store


def auth(key):
    return {"Authorization": f"Bearer {key}"}


def form(text=None, files=(), client_message_id="c1", kind=None):
    data = FormData()
    if text is not None:
        data.add_field("text", text)
    if client_message_id is not None:
        data.add_field("client_message_id", client_message_id)
    if kind is not None:
        data.add_field("kind", kind)
    for name, content, content_type in files:
        data.add_field("attachment", content, filename=name, content_type=content_type)
    return data


async def _with_client(app, body):
    client = TestClient(TestServer(app))
    await client.start_server()
    try:
        return await body(client)
    finally:
        await client.close()


def _upload(tmp_path, data_factory, *, bot="otto", key_ok=True, **store_args):
    app, key, hub, bridge, store = _setup(tmp_path, **store_args)

    async def go(client):
        resp = await client.post(f"/cockpit/v0/bots/{bot}/messages", data=data_factory(),
                                 headers=auth(key) if key_ok else {})
        return resp.status, await resp.json()

    status, body = run(_with_client(app, go))
    return status, body, bridge, store, hub


def _stored_files(tmp_path):
    root = tmp_path / "uploads"
    return sorted(p for p in root.rglob("*") if p.is_file()) if root.exists() else []


# The contract: upload ----------------------------------------------------------------------------

def test_a_photo_with_a_caption_is_accepted_stored_and_handed_to_the_bot(tmp_path):
    status, body, bridge, store, _hub = _upload(
        tmp_path, lambda: form("what is this?", [("IMG_0042.jpg", JPEG, "image/jpeg")]))
    assert status == 202
    assert body["attachments"] == [{"id": "a_000000000001", "name": "IMG_0042.jpg", "type": "image/jpeg",
                                    "size": len(JPEG), "sha256": body["attachments"][0]["sha256"]}]
    check_fixture("message-accepted-attachment.json", body)
    assert bridge.sent == [{"bot": "otto", "text": "what is this?", "id": "c1", "kind": "text",
                            "attachments": [("IMG_0042.jpg", "image/jpeg", JPEG)]}]


def test_an_attachment_alone_needs_no_text_but_a_message_needs_one_or_the_other(tmp_path):
    status, _body, bridge, _s, _h = _upload(tmp_path, lambda: form(None, [("a.png", PNG, "image/png")]))
    assert status == 202 and bridge.sent[0]["text"] == ""
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form(None, []))
    assert status == 400 and body["error"]["code"] == "bad_request" and bridge.sent == []


def test_images_pdfs_and_plain_files_are_accepted_and_typed_by_their_bytes(tmp_path):
    files = [("a.jpg", JPEG, "application/octet-stream"),  # a file picker's generic type
             ("b.png", PNG, "image/png"), ("c.gif", GIF, "image/gif"), ("d.webp", WEBP, "image/webp"),
             ("e.pdf", PDF, "application/pdf"), ("notes.md", TEXT, "text/markdown"), ("f.csv", b"a,b\n1,2\n", "text/csv")]
    status, body, _b, _s, _h = _upload(tmp_path, lambda: form("x", files), max_count=10)
    assert status == 202
    assert [a["type"] for a in body["attachments"]] == [
        "image/jpeg", "image/png", "image/gif", "image/webp", "application/pdf", "text/markdown", "text/csv"]


@pytest.mark.parametrize("name,content,declared", [
    ("run.exe", b"MZ\x90\x00" + b"\x00" * 64, "application/x-msdownload"),
    ("archive.zip", b"PK\x03\x04" + b"\x00" * 64, "application/zip"),
    ("video.mp4", b"\x00\x00\x00\x18ftypmp42" + b"\x00" * 64, "video/mp4"),
    ("liar.png", b"MZ\x90\x00" + b"\x00" * 64, "image/png"),  # claims an image, is not one
    ("liar.txt", b"\x00\x01\x02\xff\xfe binary", "text/plain"),  # claims text, is binary
    ("noname", b"", "application/octet-stream"),
])
def test_other_types_are_refused_with_a_plain_error_and_nothing_is_kept(tmp_path, name, content, declared):
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", [(name, content, declared)]))
    assert status == 415
    assert body["error"]["code"] == "unsupported_type"
    assert "photos" in body["error"]["message"] and "PDF" in body["error"]["message"]
    assert name not in body["error"]["message"]  # the message never repeats Burooj's file name
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_the_unsupported_type_error_is_a_recorded_fixture(tmp_path):
    _status, body, *_ = _upload(tmp_path, lambda: form("x", [("run.exe", b"MZ" + b"\0" * 64, "application/x-msdownload")]))
    check_fixture("attachment-unsupported.json", body)


def test_a_file_over_the_size_limit_is_refused_and_nothing_is_kept(tmp_path):
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", [("big.png", PNG + b"\0" * 2000, "image/png")]),
                                           max_bytes=1000)
    assert status == 413
    assert body["error"]["code"] == "attachment_too_large"
    assert "1000 bytes" in body["error"]["message"] or "kB" in body["error"]["message"] or "KB" in body["error"]["message"]
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_the_real_limit_is_twenty_mebibytes_a_file_and_five_files_a_message(tmp_path):
    assert MAX_ATTACHMENT_BYTES == 20 * 1024 * 1024
    assert MAX_ATTACHMENTS == 5
    over = PNG + b"\0" * (MAX_ATTACHMENT_BYTES - len(PNG) + 1)  # one byte over, with the default limits
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", [("big.png", over, "image/png")]))
    assert status == 413 and body["error"]["code"] == "attachment_too_large"
    assert bridge.sent == [] and _stored_files(tmp_path) == []
    check_fixture("attachment-too-large.json", body)


def test_a_file_exactly_at_the_limit_is_accepted_and_one_byte_over_is_not(tmp_path):
    at = PNG + b"\0" * (1000 - len(PNG))
    status, *_ = _upload(tmp_path, lambda: form("x", [("a.png", at, "image/png")]), max_bytes=1000)
    assert status == 202
    status, body, *_ = _upload(tmp_path / "two", lambda: form("x", [("a.png", at + b"\0", "image/png")]), max_bytes=1000)
    assert status == 413 and body["error"]["code"] == "attachment_too_large"


def test_too_many_files_in_one_message_are_refused(tmp_path):
    files = [(f"{i}.png", PNG, "image/png") for i in range(MAX_ATTACHMENTS + 1)]
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", files))
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert str(MAX_ATTACHMENTS) in body["error"]["message"]
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_the_whole_message_has_a_size_limit_too(tmp_path):
    files = [(f"{i}.png", PNG + b"\0" * 400, "image/png") for i in range(3)]
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", files), max_bytes=1000, max_total_bytes=1200)
    assert status == 413 and body["error"]["code"] == "attachment_too_large"
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_a_voice_turn_cannot_carry_attachments(tmp_path):
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("hi", [("a.png", PNG, "image/png")], kind="voice_turn"))
    assert status == 400 and body["error"]["code"] == "bad_request" and bridge.sent == []


def test_a_voice_message_cannot_carry_attachments_and_a_recording_is_refused_whatever_the_kind(tmp_path):
    """T-224: a voice message is its transcript and nothing else, and no audio type is accepted at all,
    so a recording can never be stored by this route."""
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("hi", [("a.png", PNG, "image/png")], kind="voice_message"))
    assert status == 400 and body["error"]["code"] == "bad_request" and bridge.sent == []
    memo = b"\x00\x00\x00\x20ftypM4A " + b"\x00" * 40
    for kind in (None, "voice_message", "voice_turn"):
        status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("hi", [("memo.m4a", memo, "audio/mp4")], kind=kind))
        assert status in (400, 415) and bridge.sent == [], kind
    assert _stored_files(tmp_path) == []


def test_an_unknown_bot_keeps_nothing(tmp_path):
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", [("a.png", PNG, "image/png")]), bot="nobody")
    assert status == 404 and body["error"]["code"] == "unknown_bot"
    assert _stored_files(tmp_path) == []


# Auth ---------------------------------------------------------------------------------------------

def test_an_upload_without_a_valid_key_is_refused_before_anything_is_read_or_kept(tmp_path):
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("x", [("a.png", PNG, "image/png")]), key_ok=False)
    assert status == 401 and body["error"]["code"] == "unauthorized"
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_downloading_an_attachment_needs_the_key_too(tmp_path):
    app, key, _hub, _bridge, _store = _setup(tmp_path)

    async def go(client):
        up = await client.post("/cockpit/v0/bots/otto/messages",
                               data=form("x", [("a.png", PNG, "image/png")]), headers=auth(key))
        attachment = (await up.json())["attachments"][0]["id"]
        path = f"/cockpit/v0/bots/otto/attachments/{attachment}"
        return [(await client.get(path, headers=h)).status for h in ({}, auth("cpr_wrong"), auth(key))]

    assert run(_with_client(app, go)) == [401, 401, 200]


# What is kept ------------------------------------------------------------------------------------

def test_an_attachment_can_be_fetched_back_by_the_bot_it_was_sent_to_only(tmp_path):
    app, key, _hub, _bridge, _store = _setup(tmp_path)

    async def go(client):
        up = await client.post("/cockpit/v0/bots/otto/messages",
                               data=form("x", [("pic.png", PNG, "image/png")]), headers=auth(key))
        attachment = (await up.json())["attachments"][0]["id"]
        mine = await client.get(f"/cockpit/v0/bots/otto/attachments/{attachment}", headers=auth(key))
        other_bot = await client.get(f"/cockpit/v0/bots/rose/attachments/{attachment}", headers=auth(key))
        unknown = await client.get("/cockpit/v0/bots/otto/attachments/a_nothing", headers=auth(key))
        traversal = await client.get("/cockpit/v0/bots/otto/attachments/..%2Fdevices.json", headers=auth(key))
        return (mine.status, mine.headers["Content-Type"], await mine.read(), mine.headers.get("Cache-Control"),
                mine.headers.get("X-Content-Type-Options"), mine.headers.get("Content-Disposition"),
                other_bot.status, unknown.status, traversal.status)

    status, ctype, body, cache, nosniff, disposition, other, unknown, traversal = run(_with_client(app, go))
    assert (status, ctype, body) == (200, "image/png", PNG)
    assert cache == "private, no-store" and nosniff == "nosniff"
    assert disposition is not None and disposition.startswith("attachment")
    assert (other, unknown, traversal) == (404, 404, 404)


def test_uploads_are_kept_owner_only_under_a_random_name_never_the_file_name(tmp_path):
    _status, _body, _bridge, store, _hub = _upload(tmp_path, lambda: form("x", [(SECRET_NAME, SECRET_BODY, "application/pdf")]))
    files = _stored_files(tmp_path)
    assert files, "the upload is kept"
    for path in files:
        assert "SECRET" not in str(path) and "tax" not in str(path)
        assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert stat.S_IMODE((tmp_path / "uploads").stat().st_mode) == 0o700


def test_uploads_are_deleted_after_the_retention_period_and_not_before(tmp_path):
    _s, _b, _bridge, store, _h = _upload(tmp_path, lambda: form("x", [("a.png", PNG, "image/png")]))
    assert store.retention_days == 30
    kept = time.time()
    assert store.purge(now=kept + 29 * 86400) == 0 and _stored_files(tmp_path)
    assert store.purge(now=kept + 31 * 86400) == 1 and _stored_files(tmp_path) == []


def test_an_expired_attachment_is_gone_but_the_message_still_names_it(tmp_path):
    app, key, hub, _bridge, store = _setup(tmp_path)

    async def go(client):
        up = await client.post("/cockpit/v0/bots/otto/messages",
                               data=form("x", [("a.png", PNG, "image/png")]), headers=auth(key))
        attachment = (await up.json())["attachments"][0]["id"]
        store.purge(now=time.time() + 31 * 86400)
        gone = await client.get(f"/cockpit/v0/bots/otto/attachments/{attachment}", headers=auth(key))
        await asyncio_sleep()
        history = await client.get("/cockpit/v0/bots/otto/history", headers=auth(key))
        return gone.status, (await history.json())["messages"]

    gone, messages = run(_with_client(app, go))
    assert gone == 404
    assert [a["name"] for a in messages[0]["attachments"]] == ["a.png"]


async def asyncio_sleep():
    import asyncio
    await asyncio.sleep(0.05)  # the log writes on its worker thread


# Idempotence and history -------------------------------------------------------------------------

def test_sending_the_same_message_and_files_again_is_a_duplicate_and_keeps_nothing_new(tmp_path):
    app, key, _hub, bridge, _store = _setup(tmp_path)

    async def go(client):
        send = lambda: client.post("/cockpit/v0/bots/otto/messages",  # noqa: E731
                                   data=form("x", [("a.png", PNG, "image/png")]), headers=auth(key))
        first = await send()
        await asyncio_sleep()
        again = await send()
        return first.status, await again.json(), again.status

    first, body, status = run(_with_client(app, go))
    assert first == 202 and status == 202 and body["duplicate"] is True
    assert body["attachments"][0]["id"] == "a_000000000001"  # the first copy's, not a new one
    assert len(bridge.sent) == 1 and len(_stored_files(tmp_path)) == 2  # the file and its note
    check_fixture("message-accepted-attachment-duplicate.json", body)


def test_the_same_id_with_other_files_is_a_conflict(tmp_path):
    app, key, _hub, bridge, _store = _setup(tmp_path)

    async def go(client):
        await client.post("/cockpit/v0/bots/otto/messages", data=form("x", [("a.png", PNG, "image/png")]), headers=auth(key))
        await asyncio_sleep()
        other = await client.post("/cockpit/v0/bots/otto/messages", data=form("x", [("a.jpg", JPEG, "image/jpeg")]), headers=auth(key))
        return other.status, await other.json()

    status, body = run(_with_client(app, go))
    assert status == 409 and body["error"]["code"] == "idempotency_key_conflict" and len(bridge.sent) == 1
    assert len(_stored_files(tmp_path)) == 2  # nothing from the refused copy


def test_the_echo_and_history_carry_the_attachments(tmp_path):
    app, key, hub, _bridge, _store = _setup(tmp_path)

    async def go(client):
        await client.post("/cockpit/v0/bots/otto/messages",
                          data=form("what is this?", [("IMG_0042.jpg", JPEG, "image/jpeg")]), headers=auth(key))
        await asyncio_sleep()
        history = await (await client.get("/cockpit/v0/bots/otto/history", headers=auth(key))).json()
        return history, hub.replay("otto")

    history, replay = run(_with_client(app, go))
    echo = [e for e in replay if e["type"] == contract.MESSAGE_USER][0]
    assert [a["name"] for a in echo["data"]["attachments"]] == ["IMG_0042.jpg"]
    message = history["messages"][0]
    assert message["text"] == "what is this?"
    assert message["attachments"] == echo["data"]["attachments"]
    check_fixture("history-attachment.json", history)
    check_fixture("message-user-attachment.json", echo)


def test_a_message_without_attachments_has_none_in_history(tmp_path):
    app, key, _hub, _bridge, _store = _setup(tmp_path)

    async def go(client):
        await client.post("/cockpit/v0/bots/otto/messages", json={"text": "hi", "client_message_id": "c1"}, headers=auth(key))
        await asyncio_sleep()
        return await (await client.get("/cockpit/v0/bots/otto/history", headers=auth(key))).json()

    assert run(_with_client(app, go))["messages"][0]["attachments"] == []


# A form that is not what it says -----------------------------------------------------------------

BOUNDARY = "radio-test-boundary"


def raw_form(*parts: bytes) -> bytes:
    """A multipart body written by hand, for what aiohttp's FormData refuses to write (a bad header)."""
    out = b""
    for part in parts:
        out += b"--" + BOUNDARY.encode() + b"\r\n" + part + b"\r\n"
    return out + b"--" + BOUNDARY.encode() + b"--\r\n"


def raw_post(tmp_path, body: bytes, **store_args):
    app, key, hub, bridge, store = _setup(tmp_path, **store_args)

    async def go(client):
        resp = await client.post("/cockpit/v0/bots/otto/messages", data=body,
                                 headers={**auth(key), "Content-Type": f"multipart/form-data; boundary={BOUNDARY}"})
        return resp.status, await resp.json()

    status, answer = run(_with_client(app, go))
    return status, answer, bridge


def _field(name: str, value: str) -> bytes:
    return f'Content-Disposition: form-data; name="{name}"\r\n\r\n{value}'.encode()


def test_a_malformed_part_header_is_a_plain_400_and_the_file_name_is_not_logged(tmp_path, caplog):
    caplog.set_level(logging.DEBUG)
    nul_name = b'Content-Disposition: form-data; name="attachment"; filename="tax-return-SECRET\x00.txt"\r\n' \
               b"Content-Type: text/plain\r\n\r\nprivate-body-marker"
    status, body, bridge = raw_post(tmp_path, raw_form(_field("text", "hi"), nul_name))
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert "SECRET" not in json.dumps(body)
    # The whole log, tracebacks included: caplog.text has what a handler would write.
    assert "SECRET" not in caplog.text and "private-body-marker" not in caplog.text and "tax-return" not in caplog.text
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_a_part_header_line_that_is_far_too_long_is_a_plain_400_too(tmp_path, caplog):
    caplog.set_level(logging.DEBUG)
    long_header = b'Content-Disposition: form-data; name="attachment"; filename="SECRET-' + b"x" * 20000 + b'.txt"\r\n\r\nbody'
    status, body, bridge = raw_post(tmp_path, raw_form(long_header))
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert "SECRET" not in caplog.text
    assert bridge.sent == [] and _stored_files(tmp_path) == []


BAD_DISPOSITIONS = {
    "an invalid extended file name": b"Content-Disposition: form-data; name=\"attachment\"; filename*=UTF-8''%FF%FE-SECRET.txt",
    "a repeated parameter": b'Content-Disposition: form-data; name="attachment"; filename="a-SECRET.txt"; filename="b-SECRET.txt"',
    "a parameter that is not a token": b'Content-Disposition: form-data; name="attachment"; fi lename="SECRET.txt"',
    # These two raise from aiohttp's parser (a LookupError carrying the encoding name, an IndexError), not warn.
    "an extended file name in an unknown encoding": b"Content-Disposition: form-data; name=\"attachment\"; filename*=bogus-SECRET''%80",
    "an empty file name": b'Content-Disposition: form-data; name="attachment"; filename=',
    "an empty continuation file name": b'Content-Disposition: form-data; name="attachment"; filename*0=',
}


@pytest.mark.parametrize("where", ["first", "later"])
@pytest.mark.parametrize("what", list(BAD_DISPOSITIONS))
def test_a_bad_content_disposition_is_a_plain_400_and_no_warning_carries_the_file_name_out(tmp_path, caplog, capfd, what, where):
    """aiohttp warns, with the raw header, about a bad Content-Disposition. A warning goes to stderr, which is
    the gateway's journal, so none may escape; the form is refused like any malformed one."""
    import warnings
    caplog.set_level(logging.DEBUG)
    bad = BAD_DISPOSITIONS[what] + b"\r\nContent-Type: text/plain\r\n\r\nprivate-body-marker"
    parts = [bad, _field("text", "hi")] if where == "first" else [_field("text", "hi"), bad]
    with warnings.catch_warnings(record=True) as escaped:
        status, body, bridge = raw_post(tmp_path, raw_form(*parts))
    assert not [str(w.message) for w in escaped if "SECRET" in str(w.message)], "a warning carried the file name out"
    assert status == 400 and body["error"] == {"code": "bad_request", "message": "The attachment form is malformed."}
    seen = capfd.readouterr()
    assert "SECRET" not in seen.err + seen.out and "SECRET" not in caplog.text and "private-body-marker" not in caplog.text
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_a_nested_multipart_part_is_a_plain_400_not_a_crash(tmp_path, caplog):
    caplog.set_level(logging.DEBUG)
    nested = (b'Content-Type: multipart/mixed; boundary=inner\r\nContent-Disposition: form-data; name="attachment"\r\n\r\n'
              b"--inner\r\nContent-Type: text/plain\r\n\r\nprivate-body-marker\r\n--inner--")
    status, body, bridge = raw_post(tmp_path, raw_form(_field("text", "hi"), nested))
    assert status == 400 and body["error"] == {"code": "bad_request", "message": "The attachment form is malformed."}
    assert "Traceback" not in caplog.text and "private-body-marker" not in caplog.text
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_an_unexpected_runtime_error_is_not_dressed_up_as_a_malformed_form(tmp_path, monkeypatch, caplog):
    """Only aiohttp's "Invalid default charset" is a bad form; any other RuntimeError is a bug and answers as one."""
    from cockpit import server

    def boom(_part):
        raise RuntimeError("something-else-entirely")

    monkeypatch.setattr(server, "_part_identity", boom)
    status, body, _bridge = raw_post(tmp_path, raw_form(_field("text", "hi")))
    assert status == 500 and body["error"]["code"] == "internal_error"
    assert "something-else-entirely" in caplog.text


def test_no_aiohttp_warning_about_a_header_reaches_stderr_even_with_every_warning_switched_on(tmp_path):
    """The real guard for the file name in aiohttp's warnings: a whole process run with ``-W always``, which
    prints every warning that no filter of the plugin's own turns off, answering the bad forms. stderr is the
    gateway's journal."""
    import subprocess
    import sys
    script = (
        "import pathlib, sys, tempfile\n"
        "from cockpit.tests import test_attachments as t\n"
        "for what, bad in t.BAD_DISPOSITIONS.items():\n"
        "    raw = bad + b'\\r\\nContent-Type: text/plain\\r\\n\\r\\nprivate-body-marker'\n"
        "    for parts in ([raw, t._field('text', 'hi')], [t._field('text', 'hi'), raw]):\n"
        "        status, body, _ = t.raw_post(pathlib.Path(tempfile.mkdtemp()), t.raw_form(*parts))\n"
        "        print(status, body['error']['message'])\n"
    )
    env = dict(os.environ, PYTHONPATH=os.pathsep.join(p for p in sys.path if p))
    done = subprocess.run([sys.executable, "-W", "always", "-c", script], capture_output=True, text=True, env=env,
                          cwd=str(Path(__file__).resolve().parents[2]), timeout=60)
    assert done.returncode == 0, done.stderr
    assert done.stdout.count("400 The attachment form is malformed.") == 2 * len(BAD_DISPOSITIONS), done.stdout
    assert "SECRET" not in done.stderr and "private-body-marker" not in done.stderr, done.stderr
    assert "BadContentDisposition" not in done.stderr, done.stderr


def test_an_unrelated_warning_raised_while_a_form_is_being_read_still_reaches_stderr(tmp_path):
    """Reading a form must not swallow other code's warnings: one raised by another task while an upload sits
    waiting for the rest of a part header goes where every warning goes."""
    import subprocess
    import sys
    script = (
        "import asyncio, pathlib, tempfile, warnings\n"
        "from cockpit.tests import test_attachments as t\n"
        "app, key, hub, bridge, store = t._setup(pathlib.Path(tempfile.mkdtemp()))\n"
        "async def go(client):\n"
        "    _r, writer = await t._stalled_client(client, key, t.HALF_A_HEADER)\n"
        "    await asyncio.sleep(0.2)  # the server is now inside its wait for the rest of that header\n"
        "    warnings.warn('unrelated-warning-marker', RuntimeWarning)\n"
        "    writer.close()\n"
        "asyncio.run(t._with_client(app, go))\n"
    )
    env = dict(os.environ, PYTHONPATH=os.pathsep.join(p for p in sys.path if p))
    done = subprocess.run([sys.executable, "-W", "always", "-c", script], capture_output=True, text=True, env=env,
                          cwd=str(Path(__file__).resolve().parents[2]), timeout=60)
    assert done.returncode == 0, done.stderr
    assert "unrelated-warning-marker" in done.stderr, done.stderr


def test_the_two_header_warnings_are_switched_off_by_exactly_two_narrow_filters(tmp_path):
    import warnings
    _setup(tmp_path)  # building the app installs them
    from aiohttp.multipart import BadContentDispositionHeader, BadContentDispositionParam
    ignored = {f[2] for f in warnings.filters if f[0] == "ignore" and f[2] in (BadContentDispositionHeader, BadContentDispositionParam)}
    assert ignored == {BadContentDispositionHeader, BadContentDispositionParam}
    # And nothing broader: no blanket "ignore" of RuntimeWarning or Warning was added by the plugin.
    assert not [f for f in warnings.filters if f[0] == "ignore" and f[2] in (Warning, RuntimeWarning) and f[1] is None and f[3] is None]


# A client that stops talking --------------------------------------------------------------------

async def _stalled_client(client, key, partial_body: bytes, content_length: int = 5000):
    """A raw connection that sends part of a form and then nothing: a phone that has dropped off the network."""
    reader, writer = await asyncio.open_connection(client.server.host, client.server.port)
    writer.write(
        (f"POST /cockpit/v0/bots/otto/messages HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {key}\r\n"
         f"Content-Type: multipart/form-data; boundary={BOUNDARY}\r\nContent-Length: {content_length}\r\n\r\n").encode()
        + partial_body)
    await writer.drain()
    return reader, writer


HALF_A_HEADER = f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="attachment"; filename="a.png"\r\nContent-Ty'.encode()


def test_a_client_that_stalls_in_a_part_header_does_not_hold_up_another_upload(tmp_path):
    app, key, hub, bridge, store = _setup(tmp_path)

    async def go(client):
        _reader, writer = await _stalled_client(client, key, HALF_A_HEADER)
        await asyncio.sleep(0.2)  # the server is now waiting for the rest of that header
        started = time.monotonic()
        try:
            resp = await asyncio.wait_for(
                client.post("/cockpit/v0/bots/otto/messages", data=form("hi", [("a.png", PNG, "image/png")], client_message_id="c2"),
                            headers=auth(key)), timeout=5)
        finally:
            writer.close()
        return resp.status, time.monotonic() - started

    status, waited = run(_with_client(app, go))
    assert status == 202
    assert waited < 1.0, f"the second upload waited {waited:.1f} s behind a stalled one"


def test_a_stalled_upload_is_dropped_after_the_idle_limit_with_a_plain_408_and_keeps_nothing(tmp_path):
    app, key, hub, bridge, store = _setup(tmp_path, read_idle_seconds=0.3)

    async def go(client):
        reader, writer = await _stalled_client(client, key, HALF_A_HEADER)
        try:
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5)
            length = int([l for l in head.decode().split("\r\n") if l.lower().startswith("content-length")][0].split(":")[1])
            body = json.loads(await asyncio.wait_for(reader.readexactly(length), timeout=5))
        finally:
            writer.close()
        return head.decode().split("\r\n")[0], body

    status_line, body = run(_with_client(app, go))
    assert " 408 " in status_line
    assert body["error"]["code"] == "request_timeout" and "stalled" in body["error"]["message"]
    assert bridge.sent == [] and _stored_files(tmp_path) == []


def test_a_slow_upload_that_keeps_sending_is_not_dropped_for_being_slow(tmp_path):
    """The limit is on one stalled read, not on the whole upload: a phone on weak signal still gets there."""
    app, key, hub, bridge, store = _setup(tmp_path, read_idle_seconds=1.0)
    body = raw_form(_field("text", "hi"), _field("client_message_id", "slow-1"))

    async def go(client):
        reader, writer = await _stalled_client(client, key, b"", content_length=len(body))
        for i in range(0, len(body), 20):  # a piece every 0.15 s: the whole form takes longer than the limit, no read does
            writer.write(body[i:i + 20])
            await writer.drain()
            await asyncio.sleep(0.15)
        head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5)
        writer.close()
        return head.decode().split("\r\n")[0]

    assert " 202 " in run(_with_client(app, go))
    assert [sent["text"] for sent in bridge.sent] == ["hi"]


def test_a_first_part_named_charset_that_is_too_long_is_a_400_not_a_crash(tmp_path, caplog):
    caplog.set_level(logging.DEBUG)
    status, body, bridge = raw_post(tmp_path, raw_form(_field("_charset_", "x" * 40), _field("text", "hi")))
    assert status == 400 and body["error"] == {"code": "bad_request", "message": "The attachment form is malformed."}
    assert "Traceback" not in caplog.text
    assert bridge.sent == []


def test_a_field_that_takes_the_body_over_its_size_limit_is_a_413_like_any_other_part(tmp_path):
    status, body, bridge = raw_post(tmp_path, raw_form(_field("text", "x" * 1500)), max_total_bytes=1200)
    assert status == 413 and body["error"]["code"] == "attachment_too_large"
    assert bridge.sent == []


def test_a_form_padded_with_unknown_parts_is_refused_not_read_to_the_end(tmp_path):
    parts = [_field("text", "hi")] + [_field(f"junk{i}", "x") for i in range(200)]
    status, body, bridge = raw_post(tmp_path, raw_form(*parts))
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert bridge.sent == []


def test_parts_that_are_ignored_still_count_against_the_size_of_the_body(tmp_path):
    parts = [_field("text", "hi")] + [_field(f"junk{i}", "x" * 500) for i in range(4)]
    status, body, bridge = raw_post(tmp_path, raw_form(*parts), max_total_bytes=1200)
    assert status == 413 and body["error"]["code"] == "attachment_too_large"
    assert bridge.sent == []


def test_a_form_with_the_most_files_and_every_field_is_still_fine(tmp_path):
    files = [(f"{i}.png", PNG, "image/png") for i in range(MAX_ATTACHMENTS)]
    status, body, bridge, _s, _h = _upload(tmp_path, lambda: form("hi", files, kind="text"))
    assert status == 202 and len(body["attachments"]) == MAX_ATTACHMENTS


# Privacy -----------------------------------------------------------------------------------------

def test_nothing_about_a_file_reaches_the_log_even_when_it_is_refused(tmp_path, caplog):
    caplog.set_level(logging.DEBUG)
    _upload(tmp_path, lambda: form("x", [(SECRET_NAME, SECRET_BODY, "application/pdf")]))
    _upload(tmp_path / "bad", lambda: form("x", [(SECRET_NAME + ".exe", b"MZ" + b"\0" * 64, "application/x-msdownload")]))
    _upload(tmp_path / "big", lambda: form("x", [(SECRET_NAME, SECRET_BODY + b"\0" * 2000, "application/pdf")]), max_bytes=1000)
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert "SECRET" not in logged and "private-body-marker" not in logged and "tax-return" not in logged


def test_a_bridge_failure_leaves_no_file_behind(tmp_path):
    from cockpit.server import NotAccepted

    class Failing(AttachmentBridge):
        async def send_text(self, *args, **kwargs):
            raise NotAccepted("x")

    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    app = create_app(Failing(hub), keys, hub, attachments=AttachmentStore(tmp_path / "uploads"))

    async def go(client):
        resp = await client.post("/cockpit/v0/bots/otto/messages",
                                 data=form("x", [("a.png", PNG, "image/png")]), headers=auth(key))
        return resp.status

    assert run(_with_client(app, go)) == 503
    assert _stored_files(tmp_path) == []


def test_a_plain_json_send_still_works_and_a_backend_without_attachments_says_so(tmp_path):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    app = create_app(AttachmentBridge(hub), keys, hub)  # no attachment store

    async def go(client):
        plain = await client.post("/cockpit/v0/bots/otto/messages", json={"text": "hi"}, headers=auth(key))
        multipart = await client.post("/cockpit/v0/bots/otto/messages",
                                      data=form("x", [("a.png", PNG, "image/png")]), headers=auth(key))
        return plain.status, multipart.status, (await multipart.json())["error"]["code"]

    assert run(_with_client(app, go)) == (202, 404, "not_found")
