"""Contract v0 over HTTP, against a scripted bridge (no Hermes Agent needed)."""

from __future__ import annotations

import asyncio

from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import UnknownBot, create_app

from .conftest import FIXED_EPOCH, check_fixture, fixed_clock, run
from .sse import read_events

BOTS = [
    contract.bot("otto", "Otto", description="Keeps the day.", color="hsl(184 68% 58%)", is_default=True),
    contract.bot("rose", "Rose"),
]


class ScriptedBridge:
    def __init__(self, hub: EventHub):
        self.hub = hub
        self.sent: list[tuple[str, str, str]] = []

    async def list_bots(self):
        return BOTS

    async def send_text(self, bot_id, text, client_message_id, kind="text"):
        if bot_id not in {b["id"] for b in BOTS}:
            raise UnknownBot(bot_id)
        self.sent.append((bot_id, text, client_message_id) if kind == "text" else (bot_id, text, client_message_id, kind))
        self.hub.publish(bot_id, contract.MESSAGE_USER, {"message_id": client_message_id,
                                                         "client_message_id": client_message_id, "text": text,
                                                         "kind": kind})
        return {"client_message_id": client_message_id, "message_id": client_message_id}


def _setup(tmp_path, **hub_options):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH, **hub_options)
    bridge = ScriptedBridge(hub)
    app = create_app(bridge, keys, hub, heartbeat_seconds=0.2)
    return app, keys, key, hub, bridge


async def _client(app):
    client = TestClient(TestServer(app))
    await client.start_server()
    return client


def auth(key):
    return {"Authorization": f"Bearer {key}"}


def test_every_route_refuses_a_request_without_a_valid_key(tmp_path):
    app, keys, key, _hub, _bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            checks = []
            for method, path in [("GET", "/cockpit/v0"), ("GET", "/cockpit/v0/bots"),
                                 ("POST", "/cockpit/v0/bots/otto/messages"),
                                 ("GET", "/cockpit/v0/bots/otto/events")]:
                for headers in ({}, auth("cpr_wrong"), {"Authorization": key}):
                    resp = await client.request(method, path, headers=headers, json={"text": "hi"})
                    checks.append((path, resp.status, await resp.json()))
            return checks
        finally:
            await client.close()

    checks = run(go())
    assert {status for _p, status, _b in checks} == {401}
    check_fixture("unauthorized.json", checks[0][2])


def test_a_revoked_key_is_refused(tmp_path):
    app, keys, key, _hub, _bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            before = (await client.get("/cockpit/v0/bots", headers=auth(key))).status
            keys.revoke("radio-test")
            after = (await client.get("/cockpit/v0/bots", headers=auth(key))).status
            return before, after
        finally:
            await client.close()

    assert run(go()) == (200, 401)


def test_revoking_a_key_closes_its_open_streams(tmp_path):
    """A key revoked for a lost phone must stop a stream it already opened, not only new requests."""
    app, keys, key, hub, _bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=auth(key))
            assert stream.status == 200
            keys.revoke("radio-test")
            hub.publish("otto", contract.STATUS, {"state": "working"})
            # The stream must end (EOF) within a few heartbeats, without carrying the event.
            return await asyncio.wait_for(stream.content.read(), 3)
        finally:
            await client.close()

    rest = run(go())
    assert b"event:" not in rest


def test_the_info_route_names_the_contract_and_the_backend(tmp_path):
    app, _keys, key, hub, _bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            resp = await client.get("/cockpit/v0", headers=auth(key))
            return resp.status, await resp.json()
        finally:
            await client.close()

    # log_id names the history log (T-229): a client that sees it change starts its history sync over.
    assert run(go()) == (200, {"contract": "v0", "backend": "hermes-agent", "epoch": FIXED_EPOCH, "log_id": hub.log.log_id})


def test_the_info_route_lists_bots_whose_tools_could_not_be_mirrored(tmp_path):
    """T-245: a bridge that knows its bots run with no tools says so on the info route, and a bridge that
    doesn't (this scripted one) leaves the field out, so older bridges and clients are unaffected."""
    app, _keys, key, hub, bridge = _setup(tmp_path)
    bridge.tools_mirror_failing = lambda: ["otto"]

    async def go():
        client = await _client(app)
        try:
            resp = await client.get("/cockpit/v0", headers=auth(key))
            return resp.status, await resp.json()
        finally:
            await client.close()

    assert run(go()) == (200, {"contract": "v0", "backend": "hermes-agent", "epoch": FIXED_EPOCH,
                               "log_id": hub.log.log_id, "tools_mirror_failing": ["otto"]})


def test_errors_aiohttp_raises_itself_keep_the_contracts_shape(tmp_path):
    """A body over aiohttp's size limit, an unknown route, and a crash in the bridge still answer
    with the contract's JSON error body, not aiohttp's plain text."""
    app, _keys, key, _hub, bridge = _setup(tmp_path)

    async def broken_list_bots():
        raise RuntimeError("the bridge broke")

    async def go():
        client = await _client(app)
        try:
            out = {}
            huge = b'{"text": "' + b"a" * (1024 * 1024 + 16) + b'"}'
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(key), data=huge)
            out["too_large"] = (resp.status, resp.content_type, await resp.text())
            resp = await client.get("/cockpit/v0/nowhere", headers=auth(key))
            out["no_route"] = (resp.status, resp.content_type, await resp.text())
            bridge.list_bots = broken_list_bots
            resp = await client.get("/cockpit/v0/bots", headers=auth(key))
            out["crash"] = (resp.status, resp.content_type, await resp.text())
            return out
        finally:
            await client.close()

    import json
    out = run(go())
    for name, code, status in [("too_large", "too_long", 413), ("no_route", "not_found", 404),
                               ("crash", "internal_error", 500)]:
        got_status, content_type, text = out[name]
        assert (got_status, content_type) == (status, "application/json"), (name, got_status, text[:200])
        assert json.loads(text)["error"]["code"] == code, (name, text[:200])
    assert "the bridge broke" not in out["crash"][2]  # internals stay in the log


def test_list_bots_returns_the_bridge_list(tmp_path):
    app, _keys, key, _hub, _bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            resp = await client.get("/cockpit/v0/bots", headers=auth(key))
            return resp.status, await resp.json()
        finally:
            await client.close()

    status, body = run(go())
    assert status == 200
    assert body["contract"] == "v0"
    assert [b["id"] for b in body["bots"]] == ["otto", "rose"]


def test_sending_text_is_accepted_and_echoed_on_the_stream(tmp_path):
    app, _keys, key, _hub, bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=auth(key))
            assert stream.status == 200
            assert stream.headers["Content-Type"].startswith("text/event-stream")
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(key),
                                     json={"text": "say hi in five words", "client_message_id": "c1"})
            accepted = (resp.status, await resp.json())
            events, _raw = await read_events(stream, 1)
            return accepted, events
        finally:
            await client.close()

    (status, body), events = run(go())
    assert status == 202
    assert body == {"accepted": True, "bot": "otto", "kind": "text", "client_message_id": "c1", "message_id": "c1"}
    assert bridge.sent == [("otto", "say hi in five words", "c1")]
    assert events[0]["type"] == "message.user" and events[0]["data"]["text"] == "say hi in five words"


def test_a_voice_turn_is_accepted_as_its_own_kind(tmp_path):
    app, _keys, key, _hub, bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=auth(key))
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(key),
                                     json={"text": "what time is it", "client_message_id": "v1",
                                           "kind": "voice_turn"})
            accepted = (resp.status, await resp.json())
            events, _raw = await read_events(stream, 1)
            return accepted, events
        finally:
            await client.close()

    (status, body), events = run(go())
    assert status == 202 and body["kind"] == "voice_turn"
    assert bridge.sent == [("otto", "what time is it", "v1", "voice_turn")]
    assert events[0]["data"]["kind"] == "voice_turn"
    check_fixture("voice-turn-accepted.json", body)


def test_a_voice_message_is_accepted_as_its_own_kind(tmp_path):
    """T-224: a voice message is its own kind, so the bot, the history and the phone can tell it from a
    call's turn or typed text. It holds the transcript Burooj's phone recognised, and nothing else."""
    app, _keys, key, _hub, bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=auth(key))
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(key),
                                     json={"text": "remind me to buy cat food", "client_message_id": "vm1",
                                           "kind": "voice_message"})
            accepted = (resp.status, await resp.json())
            events, _raw = await read_events(stream, 1)
            return accepted, events
        finally:
            await client.close()

    (status, body), events = run(go())
    assert status == 202 and body["kind"] == "voice_message"
    assert bridge.sent == [("otto", "remind me to buy cat food", "vm1", "voice_message")]
    assert events[0]["data"]["kind"] == "voice_message"
    check_fixture("voice-message-accepted.json", body)


def test_bad_sends_are_refused_with_reasons(tmp_path):
    app, _keys, key, _hub, bridge = _setup(tmp_path)

    async def go():
        client = await _client(app)
        try:
            out = {}
            for name, path, body in [
                ("empty", "/cockpit/v0/bots/otto/messages", {"text": "  "}),
                ("not_text", "/cockpit/v0/bots/otto/messages", {"text": 5}),
                ("unknown_bot", "/cockpit/v0/bots/nobody/messages", {"text": "hi"}),
                ("unknown_kind", "/cockpit/v0/bots/otto/messages", {"text": "hi", "kind": "audio"}),
            ]:
                resp = await client.post(path, headers=auth(key), json=body)
                out[name] = (resp.status, await resp.json())
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(key), data=b"not json")
            out["not_json"] = (resp.status, await resp.json())
            resp = await client.get("/cockpit/v0/bots/nobody/events", headers=auth(key))
            out["unknown_stream"] = (resp.status, await resp.json())
            return out
        finally:
            await client.close()

    out = run(go())
    assert out["empty"][0] == 400 and out["not_text"][0] == 400 and out["not_json"][0] == 400
    assert out["unknown_bot"][0] == 404 and out["unknown_bot"][1]["error"]["code"] == "unknown_bot"
    assert out["unknown_stream"][0] == 404
    assert out["unknown_kind"][0] == 400 and out["unknown_kind"][1]["error"]["code"] == "bad_request"
    assert bridge.sent == []
    check_fixture("unknown-bot.json", out["unknown_bot"][1])


def test_live_only_subscription_has_a_replay_point_before_the_first_event(tmp_path):
    app, _keys, key, hub, _bridge = _setup(tmp_path)
    hub.publish("otto", contract.STATUS, {"state": "idle"})

    async def during_prepare(request, response):
        # The stream must already be listening as soon as the headers go out.
        if request.path.endswith("/otto/events") and not request.query:
            hub.publish("otto", contract.STATUS, {"state": "working"})

    app.on_response_prepare.append(during_prepare)

    async def go():
        client = await _client(app)
        try:
            base = "/cockpit/v0/bots/otto/events"
            empty = await client.get("/cockpit/v0/bots/rose/events", headers=auth(key))
            assert empty.headers.get("X-Cockpit-After") == "0"
            stream = await client.get(base, headers=auth(key))
            after = stream.headers.get("X-Cockpit-After")
            assert after == "1"
            live, _ = await read_events(stream, 1)
            again = await client.get(f"{base}?after={after}", headers=auth(key))
            replay, _ = await read_events(again, 1)
            assert replay == live and live[0]["seq"] == 2
        finally:
            await client.close()

    run(go())


def test_radio_declares_eviction_before_replaying_an_apparently_complete_result(tmp_path):
    app, _keys, key, hub, _bridge = _setup(tmp_path, replay_limit=2)
    hub.publish("otto", contract.TURN_STARTED, {"turn_id": "a", "client_message_id": "call-handoff-1"})
    for name, text in [("final", "I couldn't add milk."), ("draft", "Added milk.")]:
        hub.publish("otto", contract.MESSAGE_COMPLETED,
                    {"turn_id": "a", "role": "assistant", "message_id": name, "text": text})
    hub.publish("otto", contract.TURN_COMPLETED, {"turn_id": "a", "client_message_id": "call-handoff-1",
                                                 "outcome": "success", "outcome_confirmed": True})

    async def go():
        client = await _client(app)
        try:
            base = "/cockpit/v0/bots/otto/events"
            for after, expected in [(0, "gap"), (1, "gap"), (2, "complete")]:
                stream = await client.get(f"{base}?after={after}", headers=auth(key))
                assert stream.headers.get("X-Cockpit-Replay") == expected
                events, _ = await read_events(stream, 2)
                assert [e["seq"] for e in events] == [3, 4]
            rose = await client.get("/cockpit/v0/bots/rose/events?after=0", headers=auth(key))
            assert rose.headers.get("X-Cockpit-Replay") == "complete"
        finally:
            await client.close()

    run(go())


def test_a_reconnecting_client_gets_what_it_missed_and_heartbeats_keep_the_stream_open(tmp_path):
    app, _keys, key, hub, _bridge = _setup(tmp_path)
    for n in range(3):
        hub.publish("otto", contract.STATUS, {"state": "working", "n": n})
    hub.publish("rose", contract.STATUS, {"state": "working"})

    async def go():
        client = await _client(app)
        try:
            stream = await client.get("/cockpit/v0/bots/otto/events?after=1", headers=auth(key))
            missed, _ = await read_events(stream, 2)
            await asyncio.sleep(0.5)  # longer than the heartbeat; the stream must survive it
            hub.publish("otto", contract.STATUS, {"state": "idle"})
            live, _ = await read_events(stream, 1)
            return missed, live
        finally:
            await client.close()

    missed, live = run(go())
    assert [e["data"]["n"] for e in missed] == [1, 2]
    assert [e["seq"] for e in missed] == [2, 3]
    assert live[0]["data"] == {"state": "idle"} and live[0]["seq"] == 5


def test_streams_captured_from_the_live_plugin_keep_the_contract():
    """contract/fixtures/v0/captured-*.sse are real streams from bjslab: every frame is one v0
    envelope whose seq is the frame's id, whose type is the frame's event and a v0 type, and seq
    only grows."""
    import json

    from .conftest import FIXTURES

    paths = sorted(FIXTURES.glob("captured-*.sse"))
    assert paths
    for path in paths:
        last = 0
        for block in path.read_text("utf-8").split("\n\n"):
            fields = dict(line.split(": ", 1) for line in block.splitlines() if line and not line.startswith(":"))
            if not fields:
                continue
            event = json.loads(fields["data"])
            assert event["v"] == 0 and event["bot"] == "otto", path.name
            assert (str(event["seq"]), event["type"]) == (fields["id"], fields["event"]), path.name
            assert event["type"] in contract.EVENT_TYPES, path.name
            assert event["seq"] > last, path.name
            last = event["seq"]
