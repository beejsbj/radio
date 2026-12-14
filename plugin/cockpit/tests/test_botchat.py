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
from cockpit.botchat import BotChats, LinkFailed, NoBotChat, Ref, Refused, Update, translate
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
        # Store the row and wake the watchers, then wait this long before answering, as a live gateway may.
        self.answer_delay = 0.0
        self.lose_answer = False  # ...and then lose the answer, though the row is stored
        self.refuse: Exception | None = None
        self.first_snapshot_delay = 0.0
        self.find_error: Exception | None = None
        self.created = []  # the stub has no way to create a session; this stays empty
        self._changed: dict[str, asyncio.Event] = {}

    async def find(self, bot_id):
        if self.find_error is not None:
            error, self.find_error = self.find_error, None
            raise error
        s = self.sessions.get(bot_id)
        return Ref(session_id=s.tip, root_id=s.root) if s and s.title == "Bot Chat" else None

    async def transcript(self, bot_id, ref):
        return [dict(r) for r in self.sessions[bot_id].rows]

    async def submit(self, bot_id, ref, text, submission_id):
        self.submits.append((bot_id, submission_id, text))
        await asyncio.sleep(self.submit_delay)
        if self.refuse is not None:
            raise self.refuse
        if self.fail_submits:
            self.fail_submits -= 1
            raise LinkFailed("disconnected")
        s = self.sessions[bot_id]
        assert ref.session_id == s.tip
        if not any((r.get("display_metadata") or {}).get("submission_id") == submission_id for r in s.rows):
            s.add({"role": "user", "text": text, "display_metadata": {"submission_id": submission_id}})
            self.poke(bot_id)
        await asyncio.sleep(self.answer_delay)
        if self.lose_answer:
            raise LinkFailed("ConnectionClosed")
        return {"admission_id": "adm_" + submission_id, "status": "queued"}

    def poke(self, bot_id):
        if bot_id in self._changed:
            self._changed[bot_id].set()

    async def watch(self, bot_id, ref):
        """Like the real link: ends when the bot's Bot Chat is no longer ``ref``."""
        changed = self._changed.setdefault(bot_id, asyncio.Event())
        changed.clear()
        s = self.sessions[bot_id]
        await asyncio.sleep(self.first_snapshot_delay)
        yield Update(rows=[dict(r) for r in s.rows], working=s.working)
        while True:
            await changed.wait()
            changed.clear()
            if await self.find(bot_id) != ref:
                return
            s = self.sessions[bot_id]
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


def _go(app, body, timeout=10):
    """``body(client)`` against the app; a test that would hang fails after ``timeout`` seconds instead."""
    async def go():
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            return await asyncio.wait_for(body(client), timeout)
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
    # Whole records, tracebacks included (``exc_info``), not only their messages.
    assert not [r for r in caplog.records if secret in logging.Formatter().format(r)]


def test_translate_ignores_rows_it_cannot_place():
    rows = [{"role": "user", "text": "x", "row_id": True}, {"role": "system", "text": "y", "row_id": 3},
            {"role": "assistant", "text": "  ", "row_id": 4}, {"role": "assistant", "text": 5, "row_id": 5}]
    assert translate(rows, BOTS[1], {"otto"}) == []


# Round 2 (PR #54 review): the stream misses nothing, echoes once, and follows a replaced Bot Chat ----------

def _user_events(events, message_id):
    return [e for e in events if e["type"] == "message.user" and e["data"]["message_id"] == message_id]


def test_a_message_stored_just_after_the_client_read_history_still_reaches_the_stream(tmp_path):
    """Open the stream, then read history (the contract's order). A message stored after that read but before
    the watcher's first look at the session must still come on the stream: the stream opens only once the
    watcher knows where the session stands."""
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)
    link.first_snapshot_delay = 0.3

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        page = await (await client.get("/cockpit/v0/bots/otto/bot-chat/history", headers=auth(key))).json()
        sessions["otto"].add({"role": "assistant", "text": "Stored right after your history read."})
        link.poke("otto")
        events, _raw = await read_events(stream, 2, timeout=2)
        return page, events

    page, events = _go(app, body)
    assert "Stored right after your history read." not in [m["text"] for m in page["messages"]]
    assert [e["data"]["text"] for e in events] == ["Stored right after your history read."] * 2


def test_a_client_reconnecting_with_after_gets_what_was_stored_while_no_one_listened(tmp_path):
    app, key, _hub, bridge, link, sessions = _setup(tmp_path)

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        sessions["otto"].add({"role": "assistant", "text": "First."})
        link.poke("otto")
        events, _raw = await read_events(stream, 2, timeout=2)
        stream.close()
        for _ in range(100):
            if "otto" not in bridge.bot_chats._watchers:
                break
            await asyncio.sleep(0.01)
        assert "otto" not in bridge.bot_chats._watchers
        sessions["otto"].add({"role": "assistant", "text": "While you were away."})
        again = await client.get(f"/cockpit/v0/bots/otto/bot-chat/events?after={events[-1]['seq']}", headers=auth(key))
        later, _raw = await read_events(again, 2, timeout=2)
        return later

    assert [e["data"]["text"] for e in _go(app, body)] == ["While you were away."] * 2


def test_a_stream_whose_watcher_cannot_read_the_session_is_a_503_before_it_starts(tmp_path, monkeypatch):
    from cockpit import botchat
    monkeypatch.setattr(botchat, "BASELINE_SECONDS", 0.2)
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path)

    async def never(bot_id, ref):
        raise LinkFailed("gateway draining")
        yield  # pragma: no cover

    link.watch = never

    async def body(client):
        resp = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        return resp.status, (await resp.json())["error"]["code"]

    assert _go(app, body) == (503, "bot_chat_unreachable")


def test_a_send_the_watcher_sees_before_the_gateway_answers_is_echoed_once(tmp_path):
    app, key, _hub, bridge, link, sessions = _setup(tmp_path)
    link.answer_delay = 0.2  # the row is stored and the watcher woken well before the answer

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        status, _body = await _send(client, key, "Ask Librarian.", "c_race")
        sessions["otto"].add({"role": "assistant", "text": "Asking."})
        link.poke("otto")
        events, _raw = await read_events(stream, 3, timeout=2)
        return status, events

    status, events = _go(app, body)
    assert status == 202
    assert len(_user_events(events, "c_race")) == 1
    assert [e["type"] for e in events] == ["message.user", "message.delta", "message.completed"]
    assert bridge.bot_chats._follows["otto"].pending == {}  # pruned once its row was seen


def test_a_send_whose_answer_was_lost_after_the_row_was_stored_is_accepted_once(tmp_path):
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path)
    link.answer_delay = 0.2
    link.lose_answer = True

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        answer = await _send(client, key, "Ask Librarian.", "c_lost")
        events, _raw = await read_events(stream, 1, timeout=2)
        return answer, events

    (status, accepted), events = _go(app, body)
    assert status == 202 and accepted["message_id"] == "c_lost"
    assert len(_user_events(events, "c_lost")) == 1


def test_a_send_that_failed_unseen_is_published_when_its_row_turns_up(tmp_path):
    """The gateway may have admitted a send whose answer was lost: if its row turns up later, the watcher
    publishes it, because the failed send took back its mark."""
    app, key, _hub, bridge, link, sessions = _setup(tmp_path)
    link.fail_submits = 1

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        status, _b = await _send(client, key, "Admitted after all.", "c_late")
        sessions["otto"].add({"role": "user", "text": "Admitted after all.",
                              "display_metadata": {"submission_id": "cockpit:c_late"}})
        link.poke("otto")
        events, _raw = await read_events(stream, 1, timeout=2)
        return status, events

    status, events = _go(app, body)
    assert status == 503 and len(_user_events(events, "c_late")) == 1
    assert bridge.bot_chats._follows["otto"].pending == {}


@pytest.mark.parametrize("how", ["replaced", "renamed aside, then a new one"])
def test_the_stream_follows_a_bot_chat_hermes_agent_replaced_mid_follow(tmp_path, monkeypatch, how):
    from cockpit import botchat
    monkeypatch.setattr(botchat, "RETRY_SECONDS", 0.01)
    app, key, _hub, _bridge, link, sessions = _setup(tmp_path)
    fresh = StubSession([{"role": "assistant", "text": "A new Bot Chat.", "row_id": 50, "timestamp": T0}])
    fresh.root, fresh.tip = "sess_root_0003", "sess_root_0003"

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        if how == "renamed aside, then a new one":
            sessions["otto"].title = "Bot Chat (old)"
            link.poke("otto")
            await asyncio.sleep(0.1)
        sessions["otto"] = fresh  # row ids below what the old one had reached
        link.poke("otto")
        await asyncio.sleep(0.05)
        fresh.add({"role": "assistant", "text": "And then this."})
        link.poke("otto")
        events, _raw = await read_events(stream, 4, timeout=3)
        return events

    events = _go(app, body)
    completed = [e["data"] for e in events if e["type"] == "message.completed"]
    assert [(d["text"], d["log_id"]) for d in completed] == [("A new Bot Chat.", "botchat-sess_root_0003"),
                                                             ("And then this.", "botchat-sess_root_0003")]


@pytest.mark.parametrize("refusal,status,code", [
    (Refused("invalid_params"), 422, "bot_chat_refused"),
    (Refused("permission_denied"), 422, "bot_chat_refused"),
    (Refused("admission_conflict"), 409, "idempotency_key_conflict"),
    (LinkFailed("draining"), 503, "not_accepted"),
    (LinkFailed("runtime_draining"), 503, "not_accepted"),
])
def test_a_refusal_for_good_is_a_4xx_and_only_a_passing_one_is_a_503(tmp_path, refusal, status, code):
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path)
    link.refuse = refusal

    async def body(client):
        return await _send(client, key, "Hello.", "c_r")

    got_status, got = _go(app, body)
    assert (got_status, got["error"]["code"]) == (status, code)
    if code == "bot_chat_refused" and refusal.reason == "invalid_params":
        check_fixture("bot-chat-message-refused.json", got)


def test_closing_bot_chats_stops_every_watcher_and_waits_for_it(tmp_path):
    app, key, _hub, bridge, _link, _sessions = _setup(tmp_path)

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        watcher = bridge.bot_chats._watchers["otto"]
        await bridge.bot_chats.close()
        stream.close()
        return watcher.done(), dict(bridge.bot_chats._watchers)

    assert _go(app, body) == (True, {})


def test_a_failed_lookup_logs_no_traceback(tmp_path, caplog):
    """A lookup's exception could carry anything in its text: only its type is logged."""
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path)
    secret = "zebra-quartz-7731"
    link.find_error = RuntimeError(f"lookup failed near {secret}")

    async def body(client):
        return (await client.get("/cockpit/v0/bots/otto/bot-chat/history", headers=auth(key))).status

    with caplog.at_level(logging.DEBUG):
        assert _go(app, body) == 404
    formatted = [logging.Formatter().format(r) for r in caplog.records]
    assert formatted and not [f for f in formatted if secret in f]


def test_a_bot_chat_reader_a_whole_buffer_behind_is_dropped_alone_and_the_epoch_stays():
    """A slow Bot Chat stream can't hold events without bound: a whole replay buffer behind live events, it is
    dropped, alone. The epoch is the backend's and changes only when it restarts: a new one would tell every
    client, the Radio conversation's included, that the backend had restarted."""
    from cockpit.hub import StreamDropped
    hub = EventHub(replay_limit=3, clock=fixed_clock, epoch=FIXED_EPOCH)

    async def go():
        with hub.subscribe("otto/bot-chat", bounded=True) as slow, \
                hub.subscribe("otto/bot-chat", bounded=True) as keeping_up:
            for n in range(7):
                hub.publish("otto", contract.STATUS, {"state": "idle", "n": n}, conversation=contract.BOT_CHAT,
                            record=False)
                await keeping_up.next(timeout=1)
            with pytest.raises(StreamDropped):
                await slow.next(timeout=1)
            return hub.subscriber_count("otto/bot-chat")

    assert run(go()) == 1
    assert hub.epoch == FIXED_EPOCH


def test_a_radio_reader_far_behind_is_kept_as_before():
    """The Radio conversation's stream is unbounded, as before T-268: a reader far behind gets every event."""
    hub = EventHub(replay_limit=3, clock=fixed_clock, epoch=FIXED_EPOCH)

    async def go():
        with hub.subscribe("otto") as slow:
            for n in range(20):
                hub.publish("otto", contract.STATUS, {"state": "idle", "n": n}, record=False)
            return [(await slow.next(timeout=1))["data"]["n"] for _ in range(20)]

    assert run(go()) == list(range(20))
    assert hub.epoch == FIXED_EPOCH


def test_a_bot_chat_client_reconnecting_from_a_seq_the_buffer_no_longer_holds_is_told_to_resync():
    from cockpit.hub import StreamDropped
    hub = EventHub(replay_limit=3, clock=fixed_clock, epoch=FIXED_EPOCH)
    for n in range(7):  # seq 1-7; the buffer keeps 5-7
        hub.publish("otto", contract.STATUS, {"state": "idle", "n": n}, conversation=contract.BOT_CHAT, record=False)

    async def go():
        with hub.subscribe("otto/bot-chat", after=4, bounded=True) as caught_up:
            got = [(await caught_up.next(timeout=1))["seq"] for _ in range(3)]
        with hub.subscribe("otto/bot-chat", after=3, bounded=True) as gap:
            with pytest.raises(StreamDropped):
                await gap.next(timeout=1)
        return got

    assert run(go()) == [5, 6, 7]
    assert hub.epoch == FIXED_EPOCH


def test_opening_from_the_start_still_replays_what_the_buffer_holds_after_it_let_some_go():
    """``after=0`` is the contract's own way to open a stream: it never asks for what the buffer let go of,
    so it is never told to resync, however many events came before."""
    hub = EventHub(replay_limit=3, clock=fixed_clock, epoch=FIXED_EPOCH)
    for n in range(7):  # seq 1-7; the buffer keeps 5-7
        hub.publish("otto", contract.STATUS, {"state": "idle", "n": n}, conversation=contract.BOT_CHAT, record=False)

    async def go():
        with hub.subscribe("otto/bot-chat", after=0, bounded=True) as reader:
            return [(await reader.next(timeout=1))["seq"] for _ in range(3)]

    assert run(go()) == [5, 6, 7]


@pytest.mark.parametrize("failure", [NoBotChat("otto"), Refused("permission_denied"), LinkFailed("draining")],
                         ids=["no Bot Chat any more", "refused", "unreachable"])
def test_a_watcher_that_loses_the_session_makes_a_stream_joining_it_wait(tmp_path, monkeypatch, failure):
    """Each way the watcher can lose the session clears ``ready``: a stream that joins while it is lost
    waits for it, and is a 503 if it doesn't come back."""
    from cockpit import botchat
    monkeypatch.setattr(botchat, "RETRY_SECONDS", 0.01)
    monkeypatch.setattr(botchat, "BASELINE_SECONDS", 0.2)
    app, key, _hub, bridge, link, _sessions = _setup(tmp_path)
    real_watch = link.watch
    lost = {"now": False}

    async def watch(bot_id, ref):
        async for update in real_watch(bot_id, ref):
            if lost["now"]:
                raise failure
            yield update

    link.watch = watch

    async def body(client):
        first = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        ready = bridge.bot_chats._follows["otto"].ready
        was_ready = ready.is_set()
        lost["now"] = True
        link.poke("otto")
        for _ in range(100):
            if not ready.is_set():
                break
            await asyncio.sleep(0.01)
        joining = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        first.close()
        return first.status, was_ready, ready.is_set(), joining.status

    assert _go(app, body) == (200, True, False, 503)


def test_a_refusal_the_watcher_keeps_meeting_logs_its_traceback_once(tmp_path, monkeypatch, caplog):
    from cockpit import botchat
    monkeypatch.setattr(botchat, "RETRY_SECONDS", 0.01)
    monkeypatch.setattr(botchat, "RETRY_CAP_SECONDS", 0.01)
    app, key, _hub, bridge, link, _sessions = _setup(tmp_path)
    tries = {"n": 0}

    async def refused(bot_id, ref):
        tries["n"] += 1
        raise Refused("permission_denied")
        yield  # pragma: no cover

    async def body(client):
        bridge.bot_chats.link.watch = refused
        task = asyncio.ensure_future(bridge.bot_chats._watch("otto"))
        bridge.bot_chats._watchers["otto"] = task
        while tries["n"] < 4:
            await asyncio.sleep(0.01)
        await bridge.bot_chats.close()

    with caplog.at_level(logging.DEBUG):
        _go(app, body)
    with_traceback = [r for r in caplog.records if r.exc_info]
    assert tries["n"] >= 4 and len(with_traceback) == 1


def test_a_bot_chat_backlog_resyncs_only_that_stream_and_the_radio_epoch_stays(tmp_path):
    """Round 3's case: 501 Bot Chat messages stored while no one listened, then a reconnect. The backlog
    is more than the stream holds, so that stream gets ``stream.resync`` and ends. The Radio conversation's
    stream, open throughout, keeps going, and a new one sees the same epoch, so a call in progress keeps the
    turn it is waiting on."""
    app, key, hub, bridge, link, sessions = _setup(tmp_path)

    async def body(client):
        radio = await client.get("/cockpit/v0/bots/otto/events", headers=auth(key))
        epoch = radio.headers["X-Cockpit-Epoch"]
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        sessions["otto"].add({"role": "assistant", "text": "First."})
        link.poke("otto")
        events, _raw = await read_events(stream, 2, timeout=2)
        stream.close()
        for _ in range(100):
            if "otto" not in bridge.bot_chats._watchers:
                break
            await asyncio.sleep(0.01)
        for n in range(501):
            sessions["otto"].add({"role": "assistant", "text": f"Backlog {n}."})
        again = await client.get(f"/cockpit/v0/bots/otto/bot-chat/events?after={events[-1]['seq']}",
                                 headers=auth(key))
        resync, _raw = await read_events(again, 1, timeout=5)
        ended = await asyncio.wait_for(again.content.read(), 2)
        hub.publish("otto", contract.STATUS, {"state": "idle", "turn_id": None})
        radio_events, _raw = await read_events(radio, 1, timeout=2)
        later = await client.get("/cockpit/v0/bots/otto/events", headers=auth(key))
        info = await (await client.get("/cockpit/v0", headers=auth(key))).json()
        later.close()
        radio.close()
        return epoch, resync, ended, radio_events, later.headers["X-Cockpit-Epoch"], info["epoch"]

    epoch, resync, ended, radio_events, later_epoch, info_epoch = _go(app, body, timeout=20)
    assert [(e["type"], e["bot"], e["conversation"]) for e in resync] == [("stream.resync", "otto", "bot-chat")]
    assert b"event:" not in ended  # the stream ended after it
    assert [e["type"] for e in radio_events] == ["status"]
    assert epoch == later_epoch == info_epoch == FIXED_EPOCH == hub.epoch


def test_every_stream_a_new_watcher_serves_waits_for_its_first_snapshot(tmp_path, monkeypatch):
    """Not only the first after a restart: a stream that starts a watcher again, while the gateway can't be
    read, is a 503 rather than a stream that opens and stays silent."""
    from cockpit import botchat
    monkeypatch.setattr(botchat, "BASELINE_SECONDS", 0.2)
    app, key, _hub, bridge, link, _sessions = _setup(tmp_path)

    async def never(bot_id, ref):
        await asyncio.sleep(0.05)  # fails only after the stream has asked whether it may open
        raise LinkFailed("gateway draining")
        yield  # pragma: no cover

    async def body(client):
        first = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        first_status = first.status
        first.close()
        for _ in range(100):
            if "otto" not in bridge.bot_chats._watchers:
                break
            await asyncio.sleep(0.01)
        link.watch = never
        again = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        return first_status, again.status, (await again.json())["error"]["code"]

    assert _go(app, body) == (200, 503, "bot_chat_unreachable")


def test_a_send_whose_id_looks_like_a_row_id_hides_no_row(tmp_path):
    """Burooj's sends are matched to their stored rows by ``client_message_id``, which only Radio's own rows
    carry: a send with the id ``bc_109`` must not swallow the bot's row 109."""
    app, key, _hub, bridge, link, sessions = _setup(tmp_path)
    link.submit_delay = 0.3  # the row below is stored while the send is still pending

    async def body(client):
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))

        async def bot_writes():
            await asyncio.sleep(0.1)
            sessions["otto"].add({"role": "assistant", "text": "Row 109."})  # rows end at 108
            link.poke("otto")

        (status, _b), _ = await asyncio.gather(_send(client, key, "Hello.", "bc_109"), bot_writes())
        events, _raw = await read_events(stream, 3, timeout=2)
        return status, events

    status, events = _go(app, body)
    assert status == 202
    assert [(e["type"], e["data"]["text"]) for e in events] == [
        ("message.delta", "Row 109."), ("message.completed", "Row 109."), ("message.user", "Hello.")]
    assert bridge.bot_chats._follows["otto"].pending == {}


def test_a_send_stored_before_any_stream_opened_is_not_kept_pending(tmp_path):
    """Its row is in the first snapshot a later stream's watcher reads: the mark goes with it."""
    app, key, _hub, bridge, _link, _sessions = _setup(tmp_path)

    async def body(client):
        status, _b = await _send(client, key, "Before anyone listened.", "c_early")
        pending_before = dict(bridge.bot_chats._follows["otto"].pending)
        stream = await client.get("/cockpit/v0/bots/otto/bot-chat/events", headers=auth(key))
        await asyncio.sleep(0.05)
        stream.close()
        return status, pending_before, dict(bridge.bot_chats._follows["otto"].pending)

    assert _go(app, body) == (202, {"c_early": None}, {})


def test_a_refusal_is_logged_with_its_traceback_and_no_content(tmp_path, caplog):
    """A refusal names only the gateway's bounded reason, so its traceback is safe to log."""
    app, key, _hub, _bridge, link, _sessions = _setup(tmp_path)
    link.refuse = Refused("permission_denied")

    async def body(client):
        return await _send(client, key, "zebra-quartz-7731", "c_log")

    with caplog.at_level(logging.DEBUG):
        status, _b = _go(app, body)
    assert status == 422
    refusals = [r for r in caplog.records if "refused" in r.getMessage()]
    assert refusals and all(r.exc_info for r in refusals)
    formatted = [logging.Formatter().format(r) for r in caplog.records]
    assert any("permission_denied" in f for f in formatted)
    assert not [f for f in formatted if "zebra-quartz-7731" in f]


def test_a_client_handed_a_full_replay_is_not_dropped_by_the_next_event():
    """A client told to resync may reconnect with ``after=0``: a full replay and then a live event must not
    drop it again, or it would loop."""
    hub = EventHub(replay_limit=3, clock=fixed_clock, epoch=FIXED_EPOCH)
    for n in range(3):
        hub.publish("otto", contract.STATUS, {"state": "idle", "n": n}, conversation=contract.BOT_CHAT, record=False)

    async def go():
        with hub.subscribe("otto/bot-chat", after=0, bounded=True) as reader:
            hub.publish("otto", contract.STATUS, {"state": "idle", "n": 3}, conversation=contract.BOT_CHAT,
                        record=False)
            return [(await reader.next(timeout=1))["data"]["n"] for _ in range(4)]

    assert run(go()) == [0, 1, 2, 3]
    assert hub.epoch == FIXED_EPOCH
