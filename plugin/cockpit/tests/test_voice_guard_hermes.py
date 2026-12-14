"""``/voice`` never turns on for a Radio chat (T-260), against Hermes Agent's own gateway code.

The gateway's real ``/voice`` handler and its real "should this reply be spoken" decision run here,
on a ``GatewayRunner`` built without a live gateway; only the routing of an accepted message to that
handler is played by the test. Hermes Agent's speech tool is replaced by a recorder that fails the
test, and every non-loopback network connection is refused, so nothing here can reach (or bill) a
speech provider. State lives in a throwaway HERMES_HOME."""

from __future__ import annotations

import socket
from types import SimpleNamespace

import pytest

from .conftest import requires_hermes, run
from .test_adapter_hermes import _build_adapter, _client_for

pytestmark = requires_hermes

VOICE_COMMANDS = ["/voice on", "/voice tts", "/voice", "/VOICE on", "/voice@otto tts",
                  "@image:/tmp/x.png\n/voice tts", "  /voice enable", "/voice off", "/voice status"]


class Speech:
    """What the gateway did about speech: every call to its text-to-speech tool, and its deliveries."""

    def __init__(self):
        self.tts_calls = []


@pytest.fixture(params=[None, "otto"], ids=["live-key", "profile-key"])
def gateway(request, test_home, tmp_path, monkeypatch):
    """A cockpit adapter whose accepted messages go to Hermes Agent's real ``/voice`` handler and
    real speech decision, as ``GatewayRunner`` would run them.

    ``_adapter_profile_for_source`` is what names the profile in a chat's voice key. The live gateway
    gives ``cockpit:otto`` (the first param: no profile in the key); the second param is the
    multiplexed shape, ``otto:cockpit:otto``. The guard keeps both empty, so it depends on neither."""
    from gateway.run import GatewayRunner
    import tools.tts_tool

    adapter = _build_adapter(test_home, tmp_path)
    runner = GatewayRunner.__new__(GatewayRunner)  # no config, no adapters, no sessions
    runner._voice_mode = {}
    runner._delivery_adapter_for = lambda source: adapter
    runner._adapter_profile_for_source = lambda source: request.param
    monkeypatch.setattr(GatewayRunner, "_VOICE_MODE_PATH", tmp_path / "gateway_voice_mode.json")

    speech = Speech()

    def forbidden_tts(*args, **kwargs):
        speech.tts_calls.append((args, kwargs))
        raise AssertionError("a speech provider was called")

    monkeypatch.setattr(tools.tts_tool, "text_to_speech_tool", forbidden_tts)

    real_connect = socket.socket.connect

    def loopback_only(sock, address, *args, **kwargs):
        host = address[0] if isinstance(address, tuple) else address
        if sock.family != socket.AF_UNIX and host not in ("127.0.0.1", "::1", "localhost"):
            raise AssertionError(f"a network connection to {host!r} was attempted")
        return real_connect(sock, address, *args, **kwargs)

    monkeypatch.setattr(socket.socket, "connect", loopback_only)

    async def fake_gateway(event):
        """The part of the gateway that matters here: the slash-command dispatch to the real
        ``/voice`` handler. Any other message is simply taken."""
        from hermes_cli.commands import resolve_command
        event._gateway_accepted = True
        adapter.received.append(event)
        name = event.get_command()
        if name and getattr(resolve_command(name), "name", name) == "voice":
            await runner._handle_voice_command(event)

    adapter.handle_message = fake_gateway
    adapter.runner = runner
    adapter.speech = speech
    return adapter


def _post(adapter, text, cid, kind=None):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}
            body = {"text": text, "client_message_id": cid, **({"kind": kind} if kind else {})}
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers, json=body)
            status, answer = resp.status, await resp.json()
            history = await (await client.get("/cockpit/v0/bots/otto/history", headers=headers)).json()
            return status, answer, history
        finally:
            await client.close()

    return run(go())


def _later_reply_would_be_spoken(adapter, kind):
    """Ask Hermes Agent's own decision whether a bot's next reply in this chat is spoken, and, when
    it says yes, let it speak (``_send_voice_reply``), as the gateway does. A reply streamed to the
    phone has already been sent (``already_sent``), which is the case a voice mode speaks."""
    from gateway.platforms.event import MessageEvent, MessageType
    source = adapter.build_source(chat_id="otto", chat_name="Otto", chat_type="dm",
                                  user_id="radio", user_name="Radio")
    event = MessageEvent(text="hello", source=source,
                         message_type=MessageType.VOICE if kind == "voice_turn" else MessageType.TEXT)
    speaks = adapter.runner._should_send_voice_reply(event, "A reply.", [], already_sent=True)
    if speaks:
        run(adapter.runner._send_voice_reply(event, "A reply."))
    return speaks


@pytest.mark.parametrize("command", VOICE_COMMANDS)
def test_a_voice_command_from_a_radio_chat_leaves_voice_mode_off_and_speaks_nothing(gateway, command):
    status, answer, history = _post(gateway, command, "c1")

    assert status == 202
    # Hermes Agent's own state: the chat has no voice mode at all, in memory or on disk.
    assert gateway.runner._voice_mode == {}
    assert not gateway.runner._VOICE_MODE_PATH.exists()
    # The gateway never ran the command.
    assert gateway.received == []
    # A later reply, typed or spoken turn, is not spoken, and no speech provider was called.
    assert _later_reply_would_be_spoken(gateway, "text") is False
    assert _later_reply_would_be_spoken(gateway, "voice_turn") is False
    assert gateway.speech.tts_calls == []
    # Burooj is told, in the conversation, and a retry of the same message adds nothing.
    texts = [(m["role"], m["text"]) for m in history["messages"]]
    assert texts[0] == ("user", command)
    assert texts[1][0] == "assistant" and "stays off" in texts[1][1]
    assert "wasn't sent to the bot" in texts[1][1]  # nothing in the reply suggests the bot read it
    assert _post(gateway, command, "c1")[2]["messages"] == history["messages"]


def test_a_voice_command_spoken_on_a_call_is_declined_too(gateway):
    """A voice turn is typed text to the gateway once transcribed; a transcript that starts with the
    command would be run as one."""
    status, _, _ = _post(gateway, "/voice tts", "c1", kind="voice_turn")

    assert status == 202
    assert gateway.runner._voice_mode == {}
    assert gateway.received == []


def test_the_guard_is_what_keeps_voice_mode_off(gateway, monkeypatch):
    """The control: with the guard switched off, the same message reaches Hermes Agent's handler, turns
    voice mode on for the chat, and its next reply is spoken (through the recorder, which fails)."""
    import cockpit.voice_guard as guard
    monkeypatch.setattr(guard, "is_voice_command", lambda text: False)

    status, _, _ = _post(gateway, "/voice tts", "c1")

    assert status == 202
    assert list(gateway.runner._voice_mode) == [
        "cockpit:otto" if gateway.runner._adapter_profile_for_source(None) is None else "otto:cockpit:otto"]
    assert list(gateway.runner._voice_mode.values()) == ["all"]
    assert _later_reply_would_be_spoken_unrecorded(gateway) is True


def _later_reply_would_be_spoken_unrecorded(adapter):
    from gateway.platforms.event import MessageEvent
    source = adapter.build_source(chat_id="otto", chat_name="Otto", chat_type="dm",
                                  user_id="radio", user_name="Radio")
    return adapter.runner._should_send_voice_reply(
        MessageEvent(text="hello", source=source), "A reply.", [], already_sent=True)


@pytest.mark.parametrize("text", ["hello", "/voicemail", "what does /voice do?", "/help", "voice on",
                                  "/voices"])
def test_everything_else_still_reaches_the_gateway(gateway, text):
    status, _, history = _post(gateway, text, "c1")

    assert status == 202
    assert [e.text for e in gateway.received] == [text]
    assert [m["text"] for m in history["messages"]] == [text]


def _post_with_files(adapter, bot, text, cid, files):
    """POST a multipart message with files, twice with the same id (the retry), and read the history."""
    from aiohttp import FormData
    from aiohttp.test_utils import TestClient, TestServer
    from cockpit.server import create_app
    key = adapter.keys.issue("radio-test")

    async def go():
        client = TestClient(TestServer(create_app(adapter, adapter.keys, adapter.hub,
                                                  attachments=adapter.attachments)))
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}

            async def send():
                data = FormData()
                data.add_field("text", text)
                data.add_field("client_message_id", cid)
                for name, content, content_type in files:
                    data.add_field("attachment", content, filename=name, content_type=content_type)
                resp = await client.post(f"/cockpit/v0/bots/{bot}/messages", data=data, headers=headers)
                return resp.status, await resp.json()

            first, retry = await send(), await send()
            history = await (await client.get(f"/cockpit/v0/bots/{bot}/history", headers=headers)).json()
            return first, retry, history
        finally:
            await client.close()

    return run(go())


def _png() -> bytes:
    import struct
    import zlib

    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"\x00\xff\x00\x00")) + chunk(b"IEND", b""))


def test_a_voice_command_with_a_photo_keeps_the_photo_referenced_and_its_retry_is_a_duplicate(gateway):
    """The server saves the files before the adapter sees the text. A declined message must record them
    (so the retry matches the original instead of a 409, and the retention can remove them)."""
    first, retry, history = _post_with_files(gateway, "otto", "/voice on", "c1",
                                             [("IMG.png", _png(), "image/png")])

    assert first[0] == 202 and first[1].get("duplicate") is None
    assert retry[0] == 202 and retry[1]["duplicate"] is True
    assert retry[1]["attachments"] == first[1]["attachments"] and len(first[1]["attachments"]) == 1
    user = [m for m in history["messages"] if m["role"] == "user"]
    assert len(user) == 1 and [a["id"] for a in user[0]["attachments"]] == [first[1]["attachments"][0]["id"]]
    # Every file the upload saved is referenced by that message: none is left orphaned.
    saved = {p.name for p in gateway.attachments.root.iterdir() if not p.name.endswith(".json")}
    assert saved == {a["id"] for a in user[0]["attachments"]}
    assert gateway.received == [] and gateway.runner._voice_mode == {}


def test_the_notice_is_its_own_complete_message_even_while_the_bot_is_busy(gateway):
    """A bot in the middle of a turn keeps that turn: the notice carries no turn id, is complete at once,
    and is not held open for the turn to edit."""
    published = []
    real = gateway.hub.publish
    gateway.hub.publish = lambda bot, kind, data: (published.append((kind, data)), real(bot, kind, data))[1]
    gateway._turn_ids["otto"] = "t_busy"
    gateway._open_messages["otto"] = {}

    status, _, history = _post(gateway, "/voice on", "c1")

    assert status == 202
    notice = [(k, d) for k, d in published if d.get("role") == "assistant"]
    assert [k for k, _ in notice] == ["message.delta", "message.completed"]
    assert all(d["turn_id"] is None for _, d in notice)
    assert gateway._open_messages["otto"] == {}
    assert [m["role"] for m in history["messages"]] == ["user", "assistant"]
    assert gateway._turn_ids == {"otto": "t_busy"}  # the busy turn is untouched


def test_a_voice_command_to_a_bot_with_no_route_is_refused_like_any_other_text(gateway):
    """cook is served but has no cockpit route: 503 bot_not_routed, and nothing is echoed or answered."""
    key = gateway.keys.issue("radio-test")

    async def go():
        client = _client_for(gateway)
        await client.start_server()
        try:
            resp = await client.post("/cockpit/v0/bots/cook/messages", headers={"Authorization": f"Bearer {key}"},
                                     json={"text": "/voice on", "client_message_id": "c1"})
            history = await (await client.get("/cockpit/v0/bots/cook/history",
                                              headers={"Authorization": f"Bearer {key}"})).json()
            return resp.status, await resp.json(), history
        finally:
            await client.close()

    status, body, history = run(go())

    assert status == 503 and body["error"]["code"] == "bot_not_routed"
    assert history["messages"] == []
    assert gateway.runner._voice_mode == {}
