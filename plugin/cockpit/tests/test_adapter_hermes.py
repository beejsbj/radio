"""The adapter inside a Hermes Agent test setup: profiles in a throwaway HERMES_HOME, the real
adapter base class, and the gateway's calls played against it. These tests record the fixtures
the app's tests load."""

from __future__ import annotations

from pathlib import Path
from types import SimpleNamespace

import pytest

from .conftest import FIXED_EPOCH, check_fixture, fixed_clock, requires_hermes, run
from .sse import read_events

pytestmark = requires_hermes

PROFILES = {
    "otto": {"display_name": "Otto", "description": "Otto: keeps the day.",
             "ui_meta": {"hermes-bots": {"color": "hsl(184 68% 58%)"}}},
    "rose": {"display_name": "Rose", "description": "Rose: writes."},
    "cook": {},
}


ROUTES = [{"name": f"cockpit-{bot}", "platform": "cockpit", "chat_id": bot, "profile": bot}
          for bot in ("otto", "rose")]  # cook is deliberately left unrouted


class StubRunner:
    """The gateway runner's config and its profile-route matcher, outside a live gateway."""

    def __init__(self):
        from gateway.profile_routing import parse_profile_routes
        self.config = SimpleNamespace(multiplex_profiles=True, profile_routes=parse_profile_routes(ROUTES))

    def _profile_name_for_source(self, source, adapter_profile=None):
        from gateway.profile_routing import match_profile_route
        route = match_profile_route(self.config.profile_routes, source.platform.value,
                                    chat_id=source.chat_id, adapter_profile=adapter_profile)
        return route.profile if route else None


def _write_profiles(home: Path) -> None:
    import yaml
    (home / "profile.yaml").write_text(yaml.safe_dump({"display_name": "Hermes"}))
    for name, meta in PROFILES.items():
        pdir = home / "profiles" / name
        pdir.mkdir(parents=True, exist_ok=True)
        (pdir / "config.yaml").write_text("{}\n")
        if meta:
            (pdir / "profile.yaml").write_text(yaml.safe_dump(meta))


@pytest.fixture
def adapter(test_home, tmp_path):
    from gateway.config import PlatformConfig
    from cockpit.adapter import CockpitAdapter
    from cockpit.hub import EventHub

    _write_profiles(test_home)
    a = CockpitAdapter(PlatformConfig(enabled=True, extra={
        "host": "127.0.0.1", "port": 0, "device_store": str(tmp_path / "devices.json")}))
    a.gateway_runner = StubRunner()
    a.hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    a.received = []

    async def fake_gateway(event):
        """What the gateway does with an accepted message in streaming (send + edit) mode."""
        from gateway.platforms.event import ProcessingOutcome
        a.received.append(event)
        chat = event.source.chat_id
        await a.on_processing_start(event)
        await a.send_typing(chat)
        await a.send_typing(chat)  # the typing refresh repeats; the stream must not
        sent = await a.send(chat, "Hi")
        await a.edit_message(chat, sent.message_id, "Hi there,")
        await a.edit_message(chat, sent.message_id, "Hi there, Burooj!")
        await a.stop_typing(chat)
        await a.on_processing_complete(event, ProcessingOutcome.SUCCESS)

    a.handle_message = fake_gateway
    return a


def _client_for(adapter):
    from aiohttp.test_utils import TestClient, TestServer
    from cockpit.server import create_app
    return TestClient(TestServer(create_app(adapter, adapter.keys, adapter.hub)))


def test_discovery_registers_the_cockpit_platform(discovered_plugin):
    from gateway.config import Platform
    from gateway.platform_registry import platform_registry
    entry = platform_registry.get("cockpit")
    assert entry is not None and entry.source == "plugin" and entry.plugin_name == "cockpit"
    assert entry.display_tier == "high"  # streaming and tool progress follow the global settings
    assert Platform("cockpit").value == "cockpit"


def test_bot_list_is_every_profile_the_gateway_serves(adapter):
    from hermes_cli.profiles import profiles_to_serve
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            resp = await client.get("/cockpit/v0/bots", headers={"Authorization": f"Bearer {key}"})
            return resp.status, await resp.json()
        finally:
            await client.close()

    status, body = run(go())
    served = {"hermes" if name == "default" else name for name, _home in profiles_to_serve(multiplex=True)}
    listed = {b["id"] for b in body["bots"]}
    assert status == 200
    assert listed == served
    assert {"hermes", "otto", "rose", "cook"} <= listed
    by_id = {b["id"]: b for b in body["bots"]}
    assert by_id["otto"]["is_default"] is True and by_id["otto"]["name"] == "Otto"
    assert by_id["hermes"]["name"] == "Hermes" and by_id["cook"]["name"] == "Cook"
    assert sum(b["is_default"] for b in body["bots"]) == 1
    check_fixture("bots.json", body)


def test_listing_bots_does_not_block_the_gateways_event_loop(adapter, monkeypatch):
    """The bot list walks the profile directories and reads each profile.yaml. Done on the gateway's
    event loop, that file I/O would stall every live bot while Radio asks for the list."""
    import asyncio
    import time

    served = adapter._served_profiles

    def slow_served_profiles():
        time.sleep(0.3)  # a slow disk
        return served()

    monkeypatch.setattr(adapter, "_served_profiles", slow_served_profiles)

    async def go():
        ticks = 0

        async def other_bots():
            nonlocal ticks
            while True:
                await asyncio.sleep(0.01)
                ticks += 1

        task = asyncio.create_task(other_bots())
        await asyncio.sleep(0)
        bots = await adapter.list_bots()
        task.cancel()
        return ticks, bots

    ticks, bots = run(go())
    assert {b["id"] for b in bots} >= {"otto", "rose"}
    assert ticks >= 10, f"the event loop ran only {ticks} times while the bot list was read"


def test_a_message_runs_in_the_named_bots_profile(adapter):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            for bot in ("otto", "rose", "hermes"):
                resp = await client.post(f"/cockpit/v0/bots/{bot}/messages",
                                         headers={"Authorization": f"Bearer {key}"},
                                         json={"text": "hello", "client_message_id": f"c-{bot}"})
                assert resp.status == 202
        finally:
            await client.close()

    run(go())
    got = {(e.source.chat_id, e.source.profile, e.source.user_id, e.message_id) for e in adapter.received}
    assert got == {("otto", "otto", "burooj", "c-otto"), ("rose", "rose", "burooj", "c-rose"),
                   ("hermes", None, "burooj", "c-hermes")}
    assert "burooj" in adapter.config.extra["allow_from"]


def test_a_bot_without_a_route_is_refused_before_it_reaches_the_gateway(adapter):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            resp = await client.post("/cockpit/v0/bots/cook/messages",
                                     headers={"Authorization": f"Bearer {key}"}, json={"text": "hello"})
            return resp.status, await resp.json()
        finally:
            await client.close()

    status, body = run(go())
    assert status == 503 and body["error"]["code"] == "bot_not_routed"
    assert adapter.received == []
    check_fixture("bot-not-routed.json", body)


def test_a_streamed_reply_grows_in_place_on_the_bot_stream(adapter):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=headers)
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers,
                                     json={"text": "say hi in five words", "client_message_id": "c1"})
            accepted = await resp.json()
            events, raw = await read_events(stream, 9)
            return accepted, events, raw
        finally:
            await client.close()

    accepted, events, raw = run(go())
    types = [e["type"] for e in events]
    assert types == ["message.user", "turn.started", "status", "message.delta", "message.delta",
                     "message.delta", "status", "message.completed", "turn.completed"]
    deltas = [e["data"] for e in events if e["type"] == "message.delta"]
    assert [d["text"] for d in deltas] == ["Hi", "Hi there,", "Hi there, Burooj!"]
    assert [d["delta"] for d in deltas] == ["Hi", " there,", " Burooj!"]
    assert len({d["message_id"] for d in deltas}) == 1
    turn_id = events[1]["data"]["turn_id"]
    assert all(e["data"].get("turn_id") == turn_id for e in events[1:])
    assert events[-1]["data"]["outcome"] == "success"
    assert events[-2]["data"]["text"] == "Hi there, Burooj!"
    # Ids are random per run; the recorded fixture pins them so the app tests stay stable.
    check_fixture("message-accepted.json", accepted)
    check_fixture("stream-otto-reply.json", _stable_ids(events))
    check_fixture("stream-otto-reply.sse", _stable_ids_text(raw, events))


def _id_map(events):
    mapping = {}
    for e in events:
        for field in ("turn_id", "message_id"):
            value = e["data"].get(field)
            if value and value.startswith(("t_", "m_")) and value not in mapping:
                mapping[value] = f"{value[:2]}{len([v for v in mapping if v[:2] == value[:2]]) + 1:016d}"
    return mapping


def _stable_ids(events):
    import json
    text = json.dumps(events)
    for old, new in _id_map(events).items():
        text = text.replace(old, new)
    return json.loads(text)


def _stable_ids_text(raw, events):
    for old, new in _id_map(events).items():
        raw = raw.replace(old, new)
    return raw


def test_a_send_outside_any_turn_is_complete_at_once(adapter):
    run(adapter.send("rose", "A scheduled note."))
    events = adapter.hub.replay("rose")
    assert [e["type"] for e in events] == ["message.delta", "message.completed"]


def test_an_edit_that_rewrites_earlier_text_has_no_delta(adapter):
    async def go():
        from gateway.platforms.event import MessageEvent, MessageType
        source = adapter.build_source(chat_id="otto", chat_type="dm", user_id="burooj")
        await adapter.on_processing_start(MessageEvent(text="x", message_type=MessageType.TEXT,
                                                       source=source, message_id="c"))
        sent = await adapter.send("otto", "Working on it")
        await adapter.edit_message("otto", sent.message_id, "Done.", finalize=True)

    run(go())
    events = adapter.hub.replay("otto")
    last_delta = [e for e in events if e["type"] == "message.delta"][-1]
    assert last_delta["data"] == {**last_delta["data"], "text": "Done.", "delta": None}
    assert events[-1]["type"] == "message.completed"
