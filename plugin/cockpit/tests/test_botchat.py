"""Bot Chat over contract v0 (T-268, ADR 0006), against stub sessions: no Hermes Agent needed.

The stub plays a bot's Hermes Agent session titled "Bot Chat": its rows as the gateway projects them for its
clients, the gateway's own idempotency key on a submit, and a watch that sees each change. These tests record
the Bot Chat fixtures the app's tests load.
"""

from __future__ import annotations

import asyncio
import logging

import pytest
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract
from cockpit.botchat import BotChats, LinkFailed, Ref, Update, translate
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import UnknownBot, create_app

from .conftest import FIXED_EPOCH, check_fixture, fixed_clock, run
from .sse import read_events

BOTS = [
    contract.bot("librarian", "Librarian"),
    contract.bot("otto", "Otto", is_default=True),
    contract.bot("rose", "Rose"),  # has no Bot Chat, like the accountant on bjslab
]

# Synthetic rows, in the shape ``session.resume`` hands the gateway's clients (TranscriptMessage).
T0 = 1765584000.0


def otto_rows():
    return [
        {"role": "user", "text": "What's on today?", "row_id": 101, "timestamp": T0,
         "display_metadata": {"submission_id": "relay-0001"}},  # typed in the Webapp
        {"role": "assistant", "text": "Two meetings.", "row_id": 102, "timestamp": T0 + 5},
        {"role": "user", "text": "Message from \U0001F916 Librarian (@librarian): The atlas is due Friday.",
         "row_id": 103, "timestamp": T0 + 60},
        {"role": "assistant", "text": "[SILENT]", "row_id": 104, "timestamp": T0 + 61},
        {"role": "user", "text": "Background job finished.", "row_id": 105, "timestamp": T0 + 70,
         "display_kind": "internal_notification"},
        {"role": "tool", "name": "terminal", "context": "ls", "row_id": 106, "timestamp": T0 + 71},
        {"role": "user", "text": "Ask Librarian when the atlas is due.", "row_id": 107, "timestamp": T0 + 120,
         "display_metadata": {"submission_id": "cockpit:c_ask"}},  # sent from Radio
        {"role": "assistant", "text": "The Librarian says Friday.", "row_id": 108},  # no time of its own
        {"role": "user", "text": "not stored yet"},  # no row id: skipped
    ]


class StubSession:
    def __init__(self, rows, title="Bot Chat"):
        self.rows = rows
        self.title = title
        self.root, self.tip = "sess_root_0001", "sess_tip_0002"
        self.working = False

    def add(self, row):
        row = {"row_id": max(r.get("row_id") or 0 for r in self.rows) + 1, "timestamp": T0 + 600, **row}
        self.rows.append(row)


class StubLink:
    """A bot's Bot Chat as Hermes Agent's gateway would show it. ``submit`` keeps the gateway's rule: one
    admission per ``submission_id``."""

    available = True

    def __init__(self, sessions):
        self.sessions = sessions
        self.submits: list[tuple[str, str, str]] = []
        self.fail_submits = 0
        self.submit_delay = 0.0
        self.created = []  # the stub has no way to create a session; this stays empty
        self._changed: dict[str, asyncio.Event] = {}

    async def find(self, bot_id):
        s = self.sessions.get(bot_id)
        return Ref(session_id=s.tip, root_id=s.root) if s else None

    async def transcript(self, bot_id, ref):
        return [dict(r) for r in self.sessions[bot_id].rows]

    async def submit(self, bot_id, ref, text, submission_id):
        self.submits.append((bot_id, submission_id, text))
        await asyncio.sleep(self.submit_delay)
        if self.fail_submits:
            self.fail_submits -= 1
            raise LinkFailed("disconnected")
        s = self.sessions[bot_id]
        assert ref.session_id == s.tip
        if not any((r.get("display_metadata") or {}).get("submission_id") == submission_id for r in s.rows):
            s.add({"role": "user", "text": text, "display_metadata": {"submission_id": submission_id}})
            self.poke(bot_id)
        return {"admission_id": "adm_" + submission_id, "status": "queued"}

    def poke(self, bot_id):
        if bot_id in self._changed:
            self._changed[bot_id].set()

    async def watch(self, bot_id, ref):
        changed = self._changed.setdefault(bot_id, asyncio.Event())
        s = self.sessions[bot_id]
        yield Update(rows=[dict(r) for r in s.rows], working=s.working)
        while True:
            await changed.wait()
            changed.clear()
            yield Update(rows=[dict(r) for r in s.rows], working=s.working)


class Bridge:
    def __init__(self, hub, link):
        self.hub = hub
        self.sent = []
        self.bot_chats = BotChats(link, hub, self.list_bots)

    async def list_bots(self):
        return BOTS

    async def send_text(self, bot_id, text, client_message_id, kind="text"):
        if bot_id not in {b["id"] for b in BOTS}:
            raise UnknownBot(bot_id)
        self.sent.append((bot_id, text, client_message_id))
        self.hub.publish(bot_id, contract.MESSAGE_USER, {"message_id": client_message_id,
                                                         "client_message_id": client_message_id, "text": text,
                                                         "kind": kind})
        return {"client_message_id": client_message_id, "message_id": client_message_id}


def _setup(tmp_path, *, available=True):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    sessions = {"otto": StubSession(otto_rows()),
                "librarian": StubSession([{"role": "assistant", "text": "Hello.", "row_id": 9, "timestamp": T0}])}
    link = StubLink(sessions)
    link.available = available
    bridge = Bridge(hub, link)
    app = create_app(bridge, keys, hub, heartbeat_seconds=0.2)
    return app, key, hub, bridge, link, sessions


def auth(key):
    return {"Authorization": f"Bearer {key}"}


def _go(app, body):
    async def go():
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            return await body(client)
        finally:
            await client.close()
    return run(go())


# 1. The bot list shows each bot's Bot Chat -----------------------------------------------------

def test_the_bot_list_says_which_bots_have_a_bot_chat_and_radio_makes_none(tmp_path):
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)

    async def body(client):
        resp = await client.get("/cockpit/v0/bots", headers=auth(key))
        return resp.status, await resp.json()

    status, listing = _go(app, body)
    assert status == 200
    assert {b["id"]: b["bot_chat"] for b in listing["bots"]} == {"librarian": True, "otto": True, "rose": False}
    assert link.created == [] and "rose" not in sessions
    assert {s.title for s in sessions.values()} == {"Bot Chat"}
    check_fixture("bot-chat-bots.json", listing)


def test_a_backend_that_cannot_reach_bot_chats_lists_none_and_answers_no_bot_chat(tmp_path):
    """The drift guard's other half: a link missing what it needs hides Bot Chat; nothing fails."""
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path, available=False)

    async def body(client):
        listing = await (await client.get("/cockpit/v0/bots", headers=auth(key))).json()
        answers = [(await client.request(m, f"/cockpit/v0/bots/otto/bot-chat/{p}", headers=auth(key),
                                         json={"text": "hi", "client_message_id": "c1"}))
                   for m, p in (("GET", "history"), ("GET", "events"), ("POST", "messages"))]
        return listing, [(r.status, await r.json()) for r in answers]

    listing, answers = _go(app, body)
    assert all(b["bot_chat"] is False for b in listing["bots"])
    assert [(s, b["error"]["code"]) for s, b in answers] == [(404, "no_bot_chat")] * 3
    assert link.submits == []


def test_a_bot_without_a_bot_chat_and_an_unknown_bot_are_404s(tmp_path):
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)

    async def body(client):
        out = []
        for bot in ("rose", "nobody"):
            for method, path in (("GET", "history"), ("GET", "events"), ("POST", "messages")):
                resp = await client.request(method, f"/cockpit/v0/bots/{bot}/bot-chat/{path}", headers=auth(key),
                                            json={"text": "hi", "client_message_id": "c1"})
                out.append((bot, resp.status, (await resp.json())["error"]["code"]))
        return out

    out = _go(app, body)
    assert {(b, s, c) for b, s, c in out} == {("rose", 404, "no_bot_chat"), ("nobody", 404, "unknown_bot")}
    assert link.submits == [] and "rose" not in sessions  # never made one to send into
    check_fixture("no-bot-chat.json", {"error": {"code": "no_bot_chat", "message":
                                                  "'rose' has no Bot Chat here. Hermes Agent makes one; Radio never does."}})


# 2. Reading: history and live events come from the session ------------------------------------------

def test_history_comes_from_the_session_with_each_message_labelled_by_who_sent_it(tmp_path):
    app, key, hub, _bridge, _link, _sessions = _setup(tmp_path)

    async def body(client):
        resp = await client.get("/cockpit/v0/bots/otto/bot-chat/history", headers=auth(key))
        return resp.status, await resp.json()

    status, page = _go(app, body)
    assert status == 200
    assert page["conversation"] == "bot-chat" and page["next_before"] is None
    assert page["log_id"] == "botchat-sess_root_0001"
    got = [(m["position"], m["role"], m["sender"]["kind"], m["sender"]["id"], m["sender"]["name"], m["text"])
           for m in page["messages"]]
    assert got == [
        (101, "user", "burooj", None, "Burooj", "What's on today?"),
        (102, "assistant", "bot", "otto", "Otto", "Two meetings."),
        (103, "assistant", "bot", "librarian", "Librarian", "The atlas is due Friday."),
        (105, "assistant", "notice", None, "Hermes Agent", "Background job finished."),
        (107, "user", "burooj", None, "Burooj", "Ask Librarian when the atlas is due."),
        (108, "assistant", "bot", "otto", "Otto", "The Librarian says Friday."),
    ]
    by_position = {m["position"]: m for m in page["messages"]}
    # Radio's own send keeps the id the phone holds it under; a message typed elsewhere has a row id.
    assert (by_position[107]["message_id"], by_position[107]["client_message_id"]) == ("c_ask", "c_ask")
    assert (by_position[101]["message_id"], by_position[101]["client_message_id"]) == ("bc_101", None)
    assert by_position[108]["created_at"] == by_position[107]["created_at"]  # carried forward, never missing
    # Nothing of the Bot Chat was copied into Radio's own log.
    assert run(hub.log.page("otto/bot-chat"))["messages"] == []
    assert run(hub.log.page("otto"))["messages"] == []
    check_fixture("bot-chat-history.json", page)


def test_history_pages_by_position(tmp_path):
    app, key, _hub, _bridge, _link, _sessions = _setup(tmp_path)

    async def body(client):
        first = await (await client.get("/cockpit/v0/bots/otto/bot-chat/history?limit=4", headers=auth(key))).json()
        second = await (await client.get(f"/cockpit/v0/bots/otto/bot-chat/history?limit=4&before={first['next_before']}",
                                         headers=auth(key))).json()
        bad = await client.get("/cockpit/v0/bots/otto/bot-chat/history?before=0", headers=auth(key))
        return first, second, bad.status

    first, second, bad = _go(app, body)
    assert [m["position"] for m in first["messages"]] == [103, 105, 107, 108] and first["next_before"] == 103
    assert [m["position"] for m in second["messages"]] == [101, 102] and second["next_before"] is None
    assert bad == 400


def test_the_stream_carries_new_messages_in_the_session_once_each_labelled(tmp_path):
    """A bot-to-bot exchange as it lands in Otto's Bot Chat: Burooj's ask, the Librarian's answer delivered
    by ``message_agent``, and Otto's relay. Each appears once, whole, with its sender; what was there when
    the stream opened is left to history."""
    app, key, hub, _bridge, link, sessions = _setup(tmp_path)
    otto = sessions["otto"]

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events?after=0", headers=auth(key))
        assert stream.status == 200 and stream.headers["X-Cockpit-Epoch"] == FIXED_EPOCH
        await asyncio.sleep(0.05)  # the watcher's first snapshot: nothing new to publish
        otto.working = True
        otto.add({"role": "user", "text": "Ask Librarian about the map.",
                  "display_metadata": {"submission_id": "relay-0002"}})
        link.poke("otto")
        await asyncio.sleep(0.05)
        otto.working = False
        otto.add({"role": "user", "text": "Message from \U0001F916 Librarian (@librarian): The map is in the annex."})
        otto.add({"role": "assistant", "text": "It's in the annex."})
        link.poke("otto")
        await asyncio.sleep(0.05)
        link.poke("otto")  # the same rows again: nothing republished
        return await read_events(stream, 7, timeout=3)

    events, raw = _go(app, body)
    assert [e["type"] for e in events] == ["status", "message.user", "message.delta", "message.completed",
                                           "message.delta", "message.completed", "status"]
    assert all(e["bot"] == "otto" and e["conversation"] == "bot-chat" for e in events)
    assert [e["data"]["state"] for e in events if e["type"] == "status"] == ["working", "idle"]
    completed = [e["data"] for e in events if e["type"] == "message.completed"]
    assert [(d["sender"]["id"], d["text"]) for d in completed] == [("librarian", "The map is in the annex."),
                                                                   ("otto", "It's in the annex.")]
    # Nothing a bot says in a Bot Chat is kept in Radio's log or reaches the Radio conversation's stream.
    assert run(hub.log.page("otto/bot-chat"))["messages"] == []
    assert hub.replay("otto") == []
    check_fixture("stream-bot-chat.sse", raw)


def test_a_message_stored_while_the_link_was_down_still_reaches_a_client_listening_all_along(tmp_path, monkeypatch):
    from cockpit import botchat
    monkeypatch.setattr(botchat, "RETRY_SECONDS", 0.01)
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)
    real_watch = link.watch
    drops = {"left": 1}

    async def dropping_watch(bot_id, ref):
        async for update in real_watch(bot_id, ref):
            yield update
            if drops["left"]:
                drops["left"] -= 1
                # The socket drops, and a message is stored before the watcher is back.
                sessions["otto"].add({"role": "assistant", "text": "Stored while you were away."})
                raise LinkFailed("disconnected")

    link.watch = dropping_watch

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        return await read_events(stream, 2, timeout=3)

    events, _raw = _go(app, body)
    assert [(e["type"], e["data"]["text"]) for e in events] == [("message.delta", "Stored while you were away."),
                                                                ("message.completed", "Stored while you were away.")]


def test_the_watcher_stops_when_nobody_listens(tmp_path):
    app, key, _hub, bridge, _link, _sessions = _setup(tmp_path)

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        await asyncio.sleep(0.05)
        running = "otto" in bridge.bot_chats._watchers
        stream.close()
        for _ in range(50):
            await asyncio.sleep(0.02)
            if "otto" not in bridge.bot_chats._watchers:
                break
        return running, "otto" in bridge.bot_chats._watchers

    assert _go(app, body) == (True, False)


# 3. Sending: into the session exactly once ----------------------------------------------------------

def _send(client, key, text, cid, bot="otto"):
    async def one():
        resp = await client.post(f"/cockpit/v0/bots/{bot}/bot-chat/messages", headers=auth(key),
                                 json={"text": text, "client_message_id": cid})
        return resp.status, await resp.json()
    return one()


@pytest.mark.parametrize("together", [False, True], ids=["one after another", "all at once"])
def test_five_copies_of_a_message_reach_the_bot_chat_once(tmp_path, together):
    app, key, hub, bridge, link, sessions = _setup(tmp_path)
    link.submit_delay = 0.05  # long enough for copies sent together to overlap

    async def body(client):
        if together:
            answers = await asyncio.gather(*[_send(client, key, "Ask Librarian about the map.", "c_map")
                                             for _ in range(5)])
        else:
            answers = [await _send(client, key, "Ask Librarian about the map.", "c_map") for _ in range(5)]
        page = await (await client.get("/cockpit/v0/bots/otto/bot-chat/history", headers=auth(key))).json()
        return answers, page

    answers, page = _go(app, body)
    assert [s for s, _b in answers] == [202] * 5
    firsts = [b for _s, b in answers if "duplicate" not in b]
    assert len(firsts) == 1 and sum(1 for _s, b in answers if b.get("duplicate") is True) == 4
    assert link.submits == [("otto", "cockpit:c_map", "Ask Librarian about the map.")]
    in_session = [r for r in sessions["otto"].rows if r.get("text") == "Ask Librarian about the map."]
    assert len(in_session) == 1
    assert [m["message_id"] for m in page["messages"] if m["text"] == "Ask Librarian about the map."] == ["c_map"]
    # The session is still the real Bot Chat: never renamed, never replaced, and nothing went to the Radio DM.
    assert sessions["otto"].title == "Bot Chat" and link.created == [] and bridge.sent == []
    if not together:
        check_fixture("bot-chat-message-accepted.json", answers[0][1])
        check_fixture("bot-chat-message-accepted-duplicate.json", answers[1][1])


def test_a_send_the_gateway_dropped_is_tried_again_under_the_same_submission_id(tmp_path):
    """A lost answer is a 503, and the retry carries the same ``submission_id``, the gateway's own
    idempotency key, so even a first attempt that was in fact admitted is admitted once."""
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)
    link.fail_submits = 1

    async def body(client):
        return [await _send(client, key, "Hello there.", "c_hi") for _ in range(2)]

    (first, second) = _go(app, body)
    assert first[0] == 503 and first[1]["error"]["code"] == "not_accepted"
    assert second[0] == 202 and "duplicate" not in second[1]
    assert [s for _b, s, _t in link.submits] == ["cockpit:c_hi", "cockpit:c_hi"]
    assert sum(1 for r in sessions["otto"].rows if r.get("text") == "Hello there.") == 1


def test_the_same_id_with_other_text_is_a_conflict_and_ids_are_kept_apart_from_the_radio_conversation(tmp_path):
    app, key, _hub, bridge, link, _sessions = _setup(tmp_path)

    async def body(client):
        first = await _send(client, key, "One.", "c_1")
        other = await _send(client, key, "Two.", "c_1")
        dm = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(key),
                               json={"text": "Two.", "client_message_id": "c_1"})
        return first, other, dm.status

    first, other, dm = _go(app, body)
    assert first[0] == 202 and other == (409, {"error": {"code": "idempotency_key_conflict",
                                                         "message": "client_message_id was already used for a different message."}})
    assert dm == 202 and bridge.sent == [("otto", "Two.", "c_1")]  # the Radio conversation's own id space
    assert len(link.submits) == 1


@pytest.mark.parametrize("body,code", [
    ({"text": ""}, "bad_request"),
    ({"text": "hi", "kind": "voice_turn"}, "bad_request"),
    ({"text": "hi", "client_message_id": "has space"}, "bad_request"),
    ({"text": "x" * 32_001}, "too_long"),
])
def test_a_bad_bot_chat_message_is_refused_before_anything_is_sent(tmp_path, body, code):
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path)

    async def go(client):
        resp = await client.post("/cockpit/v0/bots/otto/bot-chat/messages", headers=auth(key), json=body)
        return (await resp.json())["error"]["code"]

    assert _go(app, go) == code and link.submits == []


# 6. Privacy -----------------------------------------------------------------------------------

def test_every_bot_chat_route_needs_the_device_key(tmp_path):
    app, _key, _hub, _bridge, link, _sessions = _setup(tmp_path)

    async def body(client):
        out = []
        for method, path in (("GET", "history"), ("GET", "events"), ("POST", "messages")):
            for headers in ({}, auth("cpr_wrong")):
                resp = await client.request(method, f"/cockpit/v0/bots/otto/bot-chat/{path}", headers=headers,
                                            json={"text": "hi"})
                out.append(resp.status)
        return out

    assert set(_go(app, body)) == {401}
    assert link.submits == []


def test_no_bot_chat_text_reaches_the_logs(tmp_path, caplog):
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)
    secret = "zebra-quartz-7731"
    sessions["otto"].rows.append({"role": "assistant", "text": f"old {secret}", "row_id": 150, "timestamp": T0})

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        await asyncio.sleep(0.05)
        await (await client.get("/cockpit/v0/bots/otto/bot-chat/history", headers=auth(key))).json()
        await _send(client, key, f"ask {secret}", "c_s")
        link.fail_submits = 1
        await _send(client, key, f"again {secret}", "c_t")
        sessions["otto"].add({"role": "user", "text": f"Message from \U0001F916 Librarian (@librarian): {secret}"})
        link.poke("otto")
        await read_events(stream, 2, timeout=3)  # the echo, then the Librarian's message
        stream.close()

    with caplog.at_level(logging.DEBUG):
        _go(app, body)
    assert caplog.records, "expected the plugin to log what it did"
    assert not [r for r in caplog.records if secret in r.getMessage()]


def test_translate_ignores_rows_it_cannot_place():
    rows = [{"role": "user", "text": "x", "row_id": True}, {"role": "system", "text": "y", "row_id": 3},
            {"role": "assistant", "text": "  ", "row_id": 4}, {"role": "assistant", "text": 5, "row_id": 5}]
    assert translate(rows, BOTS[1], {"otto"}) == []
