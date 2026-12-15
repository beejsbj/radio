"""The adapter inside a Hermes Agent test setup: profiles in a throwaway HERMES_HOME, the real
adapter base class, and the gateway's calls played against it. These tests record the fixtures
the app's tests load."""

from __future__ import annotations

import asyncio
import os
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
        self._draining = False  # the real runner's flag: set while the gateway drains for a restart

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


@pytest.fixture(autouse=True)
def no_message_log_left_open(monkeypatch):
    """Every history log a test opens is closed by the time it ends (T-244: two were not)."""
    from cockpit.history import MessageLog

    opened = []
    real_init = MessageLog.__init__

    def tracking(self, *args, **kwargs):
        real_init(self, *args, **kwargs)
        opened.append(self)

    monkeypatch.setattr(MessageLog, "__init__", tracking)
    yield
    left_open = [log for log in opened if not log._closed]
    for log in left_open:
        log.close()
    assert not left_open, f"{len(left_open)} message log(s) left open by the test"


@pytest.fixture
def adapter(test_home, tmp_path):
    a = _build_adapter(test_home, tmp_path)
    yield a
    a.hub.log.close()


def _build_adapter(test_home, tmp_path, *, fixed_hub: bool = True, **extra):
    """The adapter as the gateway builds it, with the gateway's side played by a stub. ``fixed_hub``
    swaps in a hub with a fixed clock for the recorded fixtures, which discards whatever
    ``CockpitAdapter.__init__`` attached to its own hub (the push notifier); pass False to keep
    the adapter's own wiring."""
    from gateway.config import PlatformConfig
    from cockpit.adapter import CockpitAdapter
    from cockpit.history import MessageLog
    from cockpit.hub import EventHub

    _write_profiles(test_home)
    a = CockpitAdapter(PlatformConfig(enabled=True, extra={
        "host": "127.0.0.1", "port": 0, "device_store": str(tmp_path / "devices.json"),
        "history_store": str(tmp_path / "history.db"), **extra}))
    a.gateway_runner = StubRunner()
    if fixed_hub:
        a.hub.log.close()
        a.hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH, log=MessageLog(tmp_path / "history.db"))
    a.received = []

    async def run_turn(event):
        from gateway.platforms.event import ProcessingOutcome
        chat = event.source.chat_id
        await a.on_processing_start(event)
        await a.send_typing(chat)
        await a.send_typing(chat)  # the typing refresh repeats; the stream must not
        sent = await a.send(chat, "Hi")
        await a.edit_message(chat, sent.message_id, "Hi there,")
        await a.edit_message(chat, sent.message_id, "Hi there, Burooj!")
        await a.stop_typing(chat)
        await a.on_processing_complete(event, ProcessingOutcome.SUCCESS)

    a.gateway_accepts = True
    a.gateway_redirects = False
    a.gateway_delay = 0.0
    a.redirects = []
    a.queued = []
    a.turns = []

    async def fake_gateway(event):
        """What the gateway does with a message: say whether it took it (``_gateway_accepted``) and,
        when it did, run the turn in the background, in streaming (send + edit) mode. handle_message
        itself returns at once, as Hermes Agent's does."""
        a.received.append(event)
        if getattr(a, "gateway_drops_admitted", False):
            # Draining for a restart: admitted, then dropped with a notice. Nothing was acted on.
            event._bot_loop_admitted = True
            event._gateway_accepted = False
            return
        if getattr(a, "gateway_queues_during_drain", False):
            # Draining for a restart, with queueing during a drain on (queue or steer mode): the busy handler admits
            # the message and queues it for after the restart, which marks it accepted (``_enqueue_fifo``).
            event._bot_loop_admitted = True
            event._gateway_accepted = True
            a.queued.append(event)
            return
        if a.gateway_redirects:
            # A bot that is busy, in interrupt mode (T-267): the gateway's busy-session handler admits the
            # message (``_bot_loop_admitted``), redirects the running turn onto it and returns True, and
            # nothing marks the event accepted: ``_gateway_accepted`` stays False, as handle_message set it.
            event._bot_loop_admitted = True
            event._gateway_accepted = False
            a.redirects.append(event)
            await asyncio.sleep(a.gateway_delay)
            return
        event._gateway_accepted = a.gateway_accepts
        if a.gateway_accepts:
            a.turns.append(asyncio.ensure_future(run_turn(event)))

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
    assert entry.display_tier == "high"  # streaming follows the global settings
    assert Platform("cockpit").value == "cockpit"


def test_tool_progress_messages_are_off_for_radio_in_every_profile(discovered_plugin):
    """Radio draws its own working line from live status (T-222), so Hermes Agent's tool-progress
    messages would show each tool twice. A turn routed to a profile reads that profile's config, which
    sets no display options, so the platform's own default decides: the plugin declares it off."""
    from gateway.display_config import resolve_tool_progress
    from gateway.platform_registry import platform_registry
    assert platform_registry.get("cockpit").display_overrides.get("tool_progress") == "off"
    assert resolve_tool_progress({}, "cockpit")[0] == "off"  # a routed profile (otto, rose, ...)
    profile = {"display": {"platforms": {"telegram": {"tool_progress": "all"}}}}  # otto's and rose's shape
    assert resolve_tool_progress(profile, "cockpit")[0] == "off"
    # The default profile sets display.tool_progress: all, which outranks a platform's default; there
    # install.sh's display.platforms.cockpit override is what turns it off.
    root = {"display": {"tool_progress": "all"}}
    assert resolve_tool_progress(root, "cockpit")[0] == "all"
    root["display"]["platforms"] = {"cockpit": {"tool_progress": False}}  # `hermes config set ... off`
    assert resolve_tool_progress(root, "cockpit")[0] == "off"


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


def _bots_through(adapter):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            resp = await client.get("/cockpit/v0/bots", headers={"Authorization": f"Bearer {key}"})
            return {b["id"]: b for b in (await resp.json())["bots"]}
        finally:
            await client.close()

    return run(go())


def test_the_bot_list_delivers_each_bots_voice(adapter):
    from cockpit import voices
    by_id = _bots_through(adapter)
    assert {"hermes", "otto", "rose", "cook"} <= set(by_id)
    for bot_id, bot in by_id.items():
        assert bot["voice"] == voices.PROVISIONAL[bot_id], bot_id
    assert by_id["otto"]["voice"] != by_id["rose"]["voice"]


def test_a_voice_set_in_the_plugins_configuration_reaches_the_bot_list(test_home, tmp_path):
    from gateway.config import PlatformConfig
    from cockpit.adapter import CockpitAdapter
    from cockpit import voices

    _write_profiles(test_home)
    a = CockpitAdapter(PlatformConfig(enabled=True, extra={
        "host": "127.0.0.1", "port": 0, "device_store": str(tmp_path / "devices.json"),
        "voices": {"rose": {"kokoro": "bf_emma", "supertonic": "F5"}, "otto": {"kokoro": "af_nonexistent"}}}))
    a.gateway_runner = StubRunner()
    try:
        by_id = _bots_through(a)
    finally:
        a.hub.log.close()
    assert by_id["rose"]["voice"] == {"kokoro": "bf_emma", "supertonic": "F5"}
    # A voice the app cannot render is left out, not delivered: Otto keeps his provisional pick.
    assert by_id["otto"]["voice"] == voices.PROVISIONAL["otto"]


def test_the_gateways_judge_chain_is_off_unless_its_config_names_providers(test_home, tmp_path):
    # T-215: out of the box the plugin asks no provider, so nothing bills and no line leaves bjslab;
    # one config line turns the chain on, in the order it is written.
    for name in ("off", "on", "training"):
        (tmp_path / name).mkdir()
    off = _build_adapter(test_home, tmp_path / "off")
    assert not off.judge.on
    # The free key trains on what it is sent, so it is refused without an explicit yes.
    on = _build_adapter(test_home, tmp_path / "on", judge_chain=["gemini-paid", "jev", "gemini-free"])
    assert on.judge.names == ["gemini-paid", "jev"]
    training = _build_adapter(test_home, tmp_path / "training", judge_chain=["gemini-paid", "jev", "gemini-free"],
                              judge_allow_training_provider=True)
    assert training.judge.names == ["gemini-paid", "jev", "gemini-free"]
    for a in (off, on, training):
        a.hub.log.close()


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


def test_a_conversation_with_the_real_adapter_is_in_history_and_a_retry_does_not_rerun_the_bot(adapter):
    key = adapter.keys.issue("radio-test")
    headers = {"Authorization": f"Bearer {key}"}

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            body = {"text": "say hi in five words", "client_message_id": "c1"}
            first = await client.post("/cockpit/v0/bots/otto/messages", headers=headers, json=body)
            retry = await client.post("/cockpit/v0/bots/otto/messages", headers=headers, json=body)
            history = await client.get("/cockpit/v0/bots/otto/history", headers=headers)
            return first.status, await retry.json(), await history.json()
        finally:
            await client.close()

    status, retry, history = run(go())
    assert status == 202 and retry["duplicate"] is True
    assert len(adapter.received) == 1  # the gateway ran the bot once
    assert [(m["role"], m["text"], m["complete"]) for m in history["messages"]] == [
        ("user", "say hi in five words", True), ("assistant", "Hi there, Burooj!", True)]


def _post(adapter, bot, text, cid):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}
            first = await client.post(f"/cockpit/v0/bots/{bot}/messages", headers=headers,
                                      json={"text": text, "client_message_id": cid})
            first = (first.status, await first.json())
            adapter.gateway_accepts = True  # the gateway recovers before the retry
            retry = await client.post(f"/cockpit/v0/bots/{bot}/messages", headers=headers,
                                      json={"text": text, "client_message_id": cid})
            retry = (retry.status, await retry.json())
            history = await (await client.get(f"/cockpit/v0/bots/{bot}/history", headers=headers)).json()
            return first, retry, history
        finally:
            await client.close()

    return run(go())


def test_a_message_the_gateway_drops_is_not_recorded_so_the_retry_reaches_the_bot(adapter):
    """handle_message can return having dropped the message (no handler, an unresolved route). If the
    echo were already in the log, every retry would be answered 'already have it' and the bot would
    never get the message."""
    adapter.gateway_accepts = False

    first, retry, history = _post(adapter, "otto", "buy cat food", "c1")

    assert first[0] == 503 and first[1]["error"]["code"] == "not_accepted"
    assert retry[0] == 202 and "duplicate" not in retry[1]  # a real attempt, not "already have it"
    assert [e.message_id for e in adapter.received] == ["c1", "c1"]  # the gateway saw it twice, took it once
    assert [(m["role"], m["text"]) for m in history["messages"]][0] == ("user", "buy cat food")
    assert [m["text"] for m in history["messages"]].count("buy cat food") == 1
    check_fixture("not-accepted.json", first[1])


# T-267: Burooj's one message to a busy Otto reached it five times, each one "Redirected" Otto's work. A busy
# bot in interrupt mode takes a message by redirecting its running turn, and the gateway never marks that
# event accepted, so the plugin answered 503 "send it again" and the phone did, with the same id, five times.

def _send_copies(adapter, text, cid, n, *, together):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}

            async def one():
                resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers,
                                         json={"text": text, "client_message_id": cid})
                return resp.status, await resp.json()

            if together:
                answers = await asyncio.gather(*[one() for _ in range(n)])
            else:
                answers = [await one() for _ in range(n)]
            history = await (await client.get("/cockpit/v0/bots/otto/history", headers=headers)).json()
            return answers, history
        finally:
            await client.close()

    return run(go())


@pytest.mark.parametrize("together", [False, True], ids=["one after another", "all at once"])
def test_a_message_to_a_busy_bot_reaches_the_gateway_once_however_often_it_is_sent(adapter, together):
    adapter.gateway_redirects = True
    adapter.gateway_delay = 0.05  # long enough for the copies sent together to overlap

    answers, history = _send_copies(adapter, "maybe ask librarian?", "c_ce081a86c84f4059", 5, together=together)

    assert [a[0] for a in answers] == [202] * 5, answers
    assert [e.message_id for e in adapter.received] == ["c_ce081a86c84f4059"], "the gateway got it more than once"
    assert len(adapter.redirects) == 1
    firsts = [a for a in answers if "duplicate" not in a[1]]
    assert len(firsts) == 1 and all(a[1].get("duplicate") is True for a in answers if a not in firsts)
    assert [m["text"] for m in history["messages"]] == ["maybe ask librarian?"]


def test_a_message_the_busy_handler_never_admitted_is_still_not_taken(adapter):
    """The marker is not a blanket pass: an event the gateway turned away before admitting it (not an
    authorized user, the bot-loop budget) is still a 503, so the retry gets another try."""
    async def refuse(event):
        event._gateway_accepted = False  # never admitted: no ``_bot_loop_admitted``

    adapter.handle_message = refuse
    first, retry, _history = _post(adapter, "otto", "buy cat food", "c1")
    assert first[0] == 503 and first[1]["error"]["code"] == "not_accepted"


def test_a_busy_bot_that_is_draining_for_a_restart_has_not_taken_the_message_so_it_is_sent_again(adapter):
    """The busy handler admits a message (``_bot_loop_admitted``) before it looks at whether the gateway is draining
    for a restart; in interrupt mode a draining gateway drops it with a "restarting" notice and acts on nothing.
    Answering "accepted" would record the message as delivered and nothing would ever send it again (T-267 round 2):
    a 503 is a few "restarting" notices while Radio retries, a lost message is worse."""
    key = adapter.keys.issue("radio-test")
    adapter.gateway_redirects = True

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}

            async def send():
                resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers,
                                         json={"text": "maybe ask librarian?", "client_message_id": "c_drain"})
                return resp.status, await resp.json()

            adapter.gateway_runner._draining = True
            adapter.gateway_drops_admitted = True  # the drain notice is all the gateway does with it
            during = [await send(), await send()]
            history_during = await (await client.get("/cockpit/v0/bots/otto/history", headers=headers)).json()
            adapter.gateway_runner._draining = False  # the restart is over
            adapter.gateway_drops_admitted = False
            after = [await send(), await send()]
            return during, history_during, after
        finally:
            await client.close()

    during, history_during, after = run(go())
    assert [d[0] for d in during] == [503, 503] and during[0][1]["error"]["code"] == "not_accepted"
    assert history_during["messages"] == [], "nothing was recorded while the gateway was draining"
    assert [a[0] for a in after] == [202, 202] and "duplicate" not in after[0][1] and after[1][1]["duplicate"] is True
    assert len(adapter.redirects) == 1, "after the drain the message reached the busy bot once"


def test_a_message_the_gateway_queued_while_draining_is_taken_and_not_sent_again(adapter):
    """T-276 (Opus re-check of T-267, finding 1): a drain turns away only what it did not keep. With queueing during a
    drain on, the busy handler queues the message for after the restart and marks it accepted; answering 503 would
    have Radio send it again, and the bot would get it twice after the restart."""
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}

            async def send():
                resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers,
                                         json={"text": "maybe ask librarian?", "client_message_id": "c_queued"})
                return resp.status, await resp.json()

            adapter.gateway_runner._draining = True
            adapter.gateway_queues_during_drain = True
            answers = [await send(), await send()]
            history = await (await client.get("/cockpit/v0/bots/otto/history", headers=headers)).json()
            return answers, history
        finally:
            await client.close()

    answers, history = run(go())
    assert [a[0] for a in answers] == [202, 202], answers
    assert "duplicate" not in answers[0][1] and answers[1][1]["duplicate"] is True
    assert [e.message_id for e in adapter.queued] == ["c_queued"], "queued for after the restart, once"
    assert [m["text"] for m in history["messages"]] == ["maybe ask librarian?"]


def test_hermes_agents_runner_still_has_the_drain_flag_the_adapter_reads():
    """T-276 (finding 2): the adapter reads the runner's ``_draining`` to tell a message dropped by a restart's drain
    from one the busy bot acted on. If Hermes Agent renames it, ``getattr(..., False)`` reads False for ever, a message
    dropped by a drain is answered "accepted", and it is lost again. This goes red first."""
    import inspect
    from gateway.run import GatewayRunner
    from gateway.run_busy import GatewayBusySessionMixin
    assert "_draining" in vars(GatewayRunner), "the runner no longer declares _draining"
    assert GatewayRunner._draining is False
    busy = inspect.getsource(GatewayBusySessionMixin._handle_active_session_busy_message)
    assert "if self._draining:" in busy and "_send_busy_drain_notice" in busy, "the busy handler no longer reads it"


def test_hermes_agents_busy_handler_still_marks_the_messages_it_admits():
    """The adapter reads ``_bot_loop_admitted`` as "the busy gateway acted on this message" (T-267). If a
    Hermes Agent update stops setting it in the busy-session handler, this goes red before a redirected
    message is answered "not accepted" again, and the day Hermes Agent marks redirects accepted itself the
    adapter's second marker can go."""
    import inspect
    from gateway.run_busy import GatewayBusySessionMixin
    source = inspect.getsource(GatewayBusySessionMixin._handle_active_session_busy_message)
    assert "event._bot_loop_admitted = True" in source
    assert "_redirect_active_turn" in inspect.getsource(GatewayBusySessionMixin._resolve_busy_steer_or_redirect)


def test_a_message_the_gateway_fails_on_is_not_recorded_either(adapter):
    async def broken(event):
        raise RuntimeError("the gateway fell over")

    adapter.handle_message = broken
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}
            resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers,
                                     json={"text": "hi", "client_message_id": "c1"})
            history = await (await client.get("/cockpit/v0/bots/otto/history", headers=headers)).json()
            return resp.status, history
        finally:
            await client.close()

    status, history = run(go())
    assert status == 500
    assert history["messages"] == []


# Voice turns (T-211) --------------------------------------------------------------------------

SPOKEN_STYLE_DIR = Path(os.environ.get("SPOKEN_STYLE_DIR")
                        or Path.home() / ".hermes" / "profiles" / "otto" / "plugins" / "spoken-style")
requires_spoken_style = pytest.mark.skipif(
    not (SPOKEN_STYLE_DIR / "__init__.py").exists(),
    reason=f"Otto's spoken-style plugin is not at {SPOKEN_STYLE_DIR} (set SPOKEN_STYLE_DIR)")


def _post_turns(adapter, turns):
    """POST each (text, client_message_id, kind) to Otto; return the stream's message.user events."""
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {key}"}
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=headers)
            for text, cid, kind in turns:
                body = {"text": text, "client_message_id": cid}
                if kind is not None:
                    body["kind"] = kind
                resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers, json=body)
                assert resp.status == 202, await resp.text()
            events, _raw = await read_events(stream, 9 * len(turns))
            return [e for e in events if e["type"] == "message.user"]
        finally:
            await client.close()

    return run(go())


def test_a_voice_turn_reaches_hermes_as_a_voice_message_holding_only_its_transcript(adapter):
    from gateway.platforms.event import MessageType

    echoed = _post_turns(adapter, [("what time is it", "v1", "voice_turn")])

    event = adapter.received[-1]
    assert event.message_type == MessageType.VOICE
    assert event.text == "what time is it"
    assert event.media_urls == [] and event.media_types == []  # no audio travels, ever
    assert (event.source.chat_id, event.source.profile, event.message_id) == ("otto", "otto", "v1")
    assert [(e["data"]["text"], e["data"]["kind"]) for e in echoed] == [("what time is it", "voice_turn")]


def test_a_spoken_yes_reaches_hermes_as_literal_words_never_as_an_approval(adapter):
    """T-218. Hermes Agent turns a bare "yes" (or "always") into /approve while an approval blocks, and lets the next
    message answer an open question, for any event that may control the gateway (gateway/run_busy.py,
    run_inbound.py). A spoken turn or voice message must never do either: anyone near the microphone of a locked
    phone can start a call. Radio answers a card only through the card routes. Typed text, from Burooj's own
    unlocked phone, keeps the gateway's behaviour."""
    _post_turns(adapter, [("yes", "v1", "voice_turn"), ("always", "vm1", "voice_message"), ("yes", "c1", None)])

    assert [(e.message_id, e.allow_gateway_control) for e in adapter.received[-3:]] == [
        ("v1", False), ("vm1", False), ("c1", True)]


def test_typed_text_still_arrives_as_text(adapter):
    from gateway.platforms.event import MessageType

    _post_turns(adapter, [("hello", "c1", None)])
    assert adapter.received[-1].message_type == MessageType.TEXT


# Voice messages (T-224) ---------------------------------------------------------------------

def test_a_voice_message_reaches_hermes_as_a_transcript_only_and_keeps_no_audio_or_words_in_logs(adapter, tmp_path, caplog):
    """The criterion's plugin test. What Hermes Agent gets for a voice message is a voice message
    event holding the words the phone recognised: no media of any kind, so nothing to transcribe or
    keep. Nothing is written beside it (no upload, no temp file), and the words are not in the log."""
    import logging
    from gateway.platforms.event import MessageType

    uploads = tmp_path / "uploads"
    words = "remind me to renew the passport on thursday"
    with caplog.at_level(logging.DEBUG):
        echoed = _post_turns(adapter, [(words, "vm1", "voice_message")])

    event = adapter.received[-1]
    assert event.message_type == MessageType.VOICE
    assert event.text == words
    assert not event.media_urls and not event.media_types and not event.media_filenames
    assert (event.source.chat_id, event.source.profile, event.message_id) == ("otto", "otto", "vm1")
    assert [(e["data"]["text"], e["data"]["kind"]) for e in echoed] == [(words, "voice_message")]
    assert not uploads.exists() or not any(uploads.rglob("*")), "a voice message stores no file"
    assert "passport" not in caplog.text and "thursday" not in caplog.text, "the transcript is never logged"


def _post_in_order_while_the_bot_is_busy(adapter, messages):
    """Post each (text, id, kind) to Otto while his first turn is still running, then let the turns
    run one at a time in the order the gateway queued them, as it does for a busy bot. Returns the
    stream's events and the history page."""
    import asyncio
    from gateway.platforms.event import ProcessingOutcome
    key = adapter.keys.issue("radio-test")
    headers = {"Authorization": f"Bearer {key}"}

    async def go():
        queue: asyncio.Queue = asyncio.Queue()
        first_turn_running = asyncio.Event()
        release = asyncio.Event()

        async def worker():
            while True:
                event = await queue.get()
                chat = event.source.chat_id
                await adapter.on_processing_start(event)
                if event.message_id == messages[0][1]:
                    first_turn_running.set()
                    await release.wait()
                await adapter.send(chat, f"reply to {event.message_id}")
                await adapter.on_processing_complete(event, ProcessingOutcome.SUCCESS)

        async def gateway(event):
            event._gateway_accepted = True
            queue.put_nowait(event)

        adapter.handle_message = gateway
        worker_task = asyncio.ensure_future(worker())
        client = _client_for(adapter)
        await client.start_server()
        try:
            stream = await client.get("/cockpit/v0/bots/otto/events", headers=headers)
            for text, message_id, kind in messages:
                body = {"text": text, "client_message_id": message_id}
                if kind is not None:
                    body["kind"] = kind
                resp = await client.post("/cockpit/v0/bots/otto/messages", headers=headers, json=body)
                assert resp.status == 202, await resp.text()
                if message_id == messages[0][1]:
                    await first_turn_running.wait()  # the rest arrive while he is busy
            release.set()
            events, _raw = await read_events(stream, 5 * len(messages))
            history = await (await client.get("/cockpit/v0/bots/otto/history", headers=headers)).json()
            return events, history
        finally:
            worker_task.cancel()
            await client.close()

    return run(go())


def test_replies_to_messages_queued_behind_a_running_turn_each_come_back_in_their_own_form_and_in_order(adapter):
    """With a stand-in gateway that queues what arrives while a turn runs (Hermes Agent's real busy
    handling is not run here, and it interrupts the running turn by default: docs/dev.md, "Voice
    messages"), a typed message, a voice message, a call's turn and another typed message each get
    their reply in their own form, in order: only the voice message's reply is a voice reply."""
    events, history = _post_in_order_while_the_bot_is_busy(adapter, [
        ("what is on today", "c1", None), ("and the passport", "vm1", "voice_message"),
        ("what time is it", "t1", "voice_turn"), ("thanks", "c2", "text")])

    replies = [(e["data"]["text"], e["data"].get("kind")) for e in events if e["type"] == "message.completed"]
    assert replies == [("reply to c1", None), ("reply to vm1", "voice_reply"),
                       ("reply to t1", None), ("reply to c2", None)]
    assert [e["data"]["client_message_id"] for e in events if e["type"] == "turn.started"] == ["c1", "vm1", "t1", "c2"]
    kinds = [(m["text"], m["kind"]) for m in history["messages"]]
    assert ("reply to vm1", "voice_reply") in kinds and ("reply to c1", "text") in kinds
    assert [k for t, k in kinds if t.startswith("reply to") and t != "reply to vm1"] == ["text"] * 3
    assert [(m["message_id"], m["kind"]) for m in history["messages"] if m["role"] == "user"] == [
        ("c1", "text"), ("vm1", "voice_message"), ("t1", "voice_turn"), ("c2", "text")]


def test_a_turn_the_gateway_starts_before_it_returns_is_still_marked_as_a_voice_reply(adapter):
    """The gateway can start a queued message's turn while ``handle_message`` is still waiting (busy
    handling awaits): the kind must already be noted then, or the reply loses its voice mark."""
    from gateway.platforms.base import ProcessingOutcome

    async def eager_gateway(event):
        event._gateway_accepted = True
        await adapter.on_processing_start(event)
        await adapter.send(event.source.chat_id, "eager reply")
        await adapter.on_processing_complete(event, ProcessingOutcome.SUCCESS)

    adapter.handle_message = eager_gateway
    run(adapter.send_text("otto", "and the passport", "vm1", "voice_message"))
    done = [e for e in adapter.hub.replay("otto") if e["type"] == "message.completed"]
    assert [(e["data"]["text"], e["data"].get("kind")) for e in done] == [("eager reply", "voice_reply")]


def test_a_voice_message_the_gateway_dropped_leaves_nothing_noted(adapter):
    """A refused message is retried by the phone under the same id; what was noted for the refused try
    must not mark a later turn."""
    from cockpit.server import NotAccepted

    adapter.gateway_accepts = False
    with pytest.raises(NotAccepted):
        run(adapter.send_text("otto", "and the passport", "vm1", "voice_message"))
    adapter._reply_forms.start("otto", "vm1")
    assert adapter._reply_forms.reply_kind("otto") is None


def test_the_reply_to_a_voice_message_is_pushed_marked_voice_and_a_typed_ones_is_not(adapter, tmp_path):
    import asyncio
    import json
    from aiohttp import web
    from aiohttp.test_utils import TestServer
    from cockpit.ntfy import NtfyPublisher, NtfyToken, PushNotifier
    from cockpit.push import PushRegistry
    from .test_push import Phone

    phone = Phone()
    adapter.keys.issue("radio-test")
    posts = []

    async def ntfy_handler(request):
        posts.append(json.loads(phone.decrypt(await request.read())))
        return web.json_response({})

    async def go():
        app = web.Application()
        app.router.add_post("/{topic}", ntfy_handler)
        ntfy = TestServer(app)
        await ntfy.start_server()
        try:
            base = f"http://127.0.0.1:{ntfy.port}"
            adapter.push = PushRegistry(tmp_path / "push.json")
            adapter.push.register("radio-test", f"{base}/upAbCd1234xyz?up=1", phone.p256dh_b64, phone.auth_b64,
                                  [d for d in adapter.keys.devices() if d.device_id == "radio-test" and d.active][-1].key_sha256)
            adapter.notifier = PushNotifier(
                adapter.push, NtfyPublisher(base, NtfyToken(env={"COCKPIT_NTFY_TOKEN": "tk_test"})),
                is_active=adapter.keys.key_active)
            adapter.hub.add_listener(adapter.notifier.on_event)
            await adapter.send_text("otto", "and the passport", "vm1", "voice_message")
            await asyncio.gather(*adapter.turns)
            await adapter.send_text("otto", "hello", "c1")
            await asyncio.gather(*adapter.turns)
            await adapter.notifier.drain()
        finally:
            await ntfy.close()

    run(go())
    assert [(p["text"], p.get("voice")) for p in posts] == [("Hi there, Burooj!", True), ("Hi there, Burooj!", None)]


@pytest.fixture
def spoken_style(test_home):
    """Otto's spoken-style plugin, loaded through Hermes Agent's own plugin discovery next to cockpit."""
    from hermes_cli.plugins import discover_plugins
    link = test_home / "plugins" / "spoken-style"
    if not link.exists():
        link.symlink_to(SPOKEN_STYLE_DIR, target_is_directory=True)
    (test_home / "config.yaml").write_text("plugins:\n  enabled:\n    - cockpit\n    - spoken-style\n")
    discover_plugins(force=True)
    return link


def _pre_llm_call_contexts(event) -> list[str]:
    """What Hermes Agent's pre_llm_call hooks add for a turn running ``event``, bound the way the
    gateway binds a turn (``set_session_vars(turn_event=…)``)."""
    from gateway.session_context import clear_session_vars, set_session_vars
    from hermes_cli.plugins import invoke_hook
    tokens = set_session_vars(platform="cockpit", chat_id=event.source.chat_id, user_id="burooj",
                              turn_event=event)
    try:
        results = invoke_hook("pre_llm_call", platform="cockpit", sender_id="burooj")
    finally:
        clear_session_vars(tokens)
    return [r["context"] for r in results if isinstance(r, dict) and r.get("context")]


@requires_spoken_style
def test_ottos_spoken_style_hook_fires_for_a_voice_turn_and_not_for_typing(adapter, spoken_style):
    _post_turns(adapter, [("what time is it", "v1", "voice_turn"), ("what time is it", "c1", "text")])
    voice, typed = adapter.received[-2:]

    voice_notes = _pre_llm_call_contexts(voice)
    typed_notes = _pre_llm_call_contexts(typed)

    assert any("spoken aloud" in note for note in voice_notes), voice_notes
    assert not any("spoken aloud" in note for note in typed_notes), typed_notes


def test_the_server_never_speaks_radios_replies(adapter):
    """Radio speaks replies on the phone; the gateway's own auto-TTS must stay off even when
    voice.auto_tts is on, or a voice turn would also buy audio nobody hears."""
    adapter._auto_tts_default = True
    assert adapter._should_auto_tts_for_chat("otto") is False


def test_a_bot_with_an_avatar_has_a_face_and_the_face_is_served(adapter, test_home):
    (test_home / "profiles" / "otto" / "assets").mkdir(parents=True)
    (test_home / "profiles" / "otto" / "assets" / "avatar.png").write_bytes(b"\x89PNG-otto")
    key = adapter.keys.issue("radio-test")
    headers = {"Authorization": f"Bearer {key}"}

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            bots = {b["id"]: b for b in (await (await client.get("/cockpit/v0/bots", headers=headers)).json())["bots"]}
            face = await client.get("/cockpit/v0/bots/otto/face", headers=headers)
            no_face = await client.get("/cockpit/v0/bots/rose/face", headers=headers)
            return bots, face.status, face.headers["Content-Type"], await face.read(), no_face.status
        finally:
            await client.close()

    bots, status, content_type, body, no_face_status = run(go())
    assert bots["otto"]["face_url"] == "/cockpit/v0/bots/otto/face"
    assert bots["rose"]["face_url"] is None
    assert (status, content_type, body) == (200, "image/png", b"\x89PNG-otto")
    assert no_face_status == 404


def test_a_reply_from_the_real_adapter_is_pushed_to_the_registered_device(adapter, tmp_path):
    """End to end inside the plugin: a send, the bot's streamed reply, and one push when it completes."""
    import json
    from aiohttp import web
    from aiohttp.test_utils import TestServer
    from cockpit.ntfy import NtfyPublisher, NtfyToken, PushNotifier
    from cockpit.push import PushRegistry
    from .test_push import Phone

    phone = Phone()
    adapter.keys.issue("radio-test")
    posts = []

    async def ntfy_handler(request):
        posts.append((request.path, request.headers.get("Authorization"), json.loads(phone.decrypt(await request.read()))))
        return web.json_response({})

    async def go():
        app = web.Application()
        app.router.add_post("/{topic}", ntfy_handler)
        ntfy = TestServer(app)
        await ntfy.start_server()
        try:
            base = f"http://127.0.0.1:{ntfy.port}"
            adapter.push = PushRegistry(tmp_path / "push.json")
            adapter.push.register("radio-test", f"{base}/upAbCd1234xyz?up=1", phone.p256dh_b64, phone.auth_b64, [d for d in adapter.keys.devices() if d.device_id == "radio-test" and d.active][-1].key_sha256)
            adapter.notifier = PushNotifier(
                adapter.push, NtfyPublisher(base, NtfyToken(env={"COCKPIT_NTFY_TOKEN": "tk_test"})),
                is_active=adapter.keys.key_active)
            adapter.hub.add_listener(adapter.notifier.on_event)
            await adapter.send_text("otto", "hello", "c1")
            await asyncio.gather(*adapter.turns)
            await adapter.notifier.drain()
        finally:
            await ntfy.close()

    import asyncio
    run(go())
    assert [(p[0], p[1], p[2]["kind"], p[2]["bot"], p[2]["text"]) for p in posts] == \
        [("/upAbCd1234xyz", "Bearer tk_test", "reply", "otto", "Hi there, Burooj!")]


def test_the_adapter_wires_its_own_push_notifier_and_a_reply_reaches_the_registered_phone(test_home, tmp_path, monkeypatch):
    """The adapter's own construction path, with nothing swapped in: ``ntfy_base_url`` in its config
    must give a notifier that listens to its hub and publishes only while the registering key is
    active. If that wiring breaks, every push fails into a log line and the other push tests, which
    build their own notifier, stay green; this one does not."""
    import asyncio
    import json
    from aiohttp import web
    from aiohttp.test_utils import TestServer
    from .test_push import Phone, register

    monkeypatch.setenv("COCKPIT_NTFY_TOKEN", "tk_wired")
    phone, lost_phone = Phone(), Phone()
    posts = []
    built = []

    async def ntfy_handler(request):
        body = await request.read()
        posts.append((request.path, request.headers.get("Authorization"), body))
        return web.json_response({})

    async def go():
        app = web.Application()
        app.router.add_post("/{topic}", ntfy_handler)
        ntfy = TestServer(app)
        await ntfy.start_server()
        try:
            base = f"http://127.0.0.1:{ntfy.port}"
            a = _build_adapter(test_home, tmp_path, fixed_hub=False, ntfy_base_url=base)
            built.append(a)
            assert a.notifier is not None, "ntfy_base_url in the config builds the notifier"
            a.keys.issue("radio-lost")
            register(a.push, a.keys, "radio-lost", f"{base}/upLostPhone1111", lost_phone)
            a.keys.revoke("radio-lost")  # a revoked key's registration must stay silent
            a.keys.issue("radio-test")
            register(a.push, a.keys, "radio-test", f"{base}/upWiredPhone222", phone)

            async def turn(event):
                from gateway.platforms.event import ProcessingOutcome
                chat = event.source.chat_id
                await a.on_processing_start(event)
                await a.send(chat, "Wired and delivered.")
                await a.on_processing_complete(event, ProcessingOutcome.SUCCESS)

            async def gateway(event):
                event._gateway_accepted = True
                a.turns.append(asyncio.ensure_future(turn(event)))

            a.turns = []
            a.handle_message = gateway
            await a.send_text("otto", "hello", "c1")
            await asyncio.gather(*a.turns)
            await a.notifier.drain()
        finally:
            await ntfy.close()

    try:
        run(go())
    finally:
        for a in built:
            a.hub.log.close()  # blocks until its queued writes are done, so not inside the loop
    assert [p[0] for p in posts] == ["/upWiredPhone222"], "exactly one push, to the active key's phone"
    [(path, authorization, body)] = posts
    assert authorization == "Bearer tk_wired"
    message = json.loads(phone.decrypt(body))
    assert (message["kind"], message["bot"], message["text"]) == ("reply", "otto", "Wired and delivered.")
