"""History pages and exactly-once sends (T-210), over HTTP against a scripted bridge.

The history endpoint reads a durable log of what crossed the event stream, so a phone that was
offline (or never connected) can draw a conversation. The send route honours the client's
``client_message_id`` as an idempotency key, the way Hermes Agent's own runs API honours
``Idempotency-Key``. No Hermes Agent is needed."""

from __future__ import annotations

import asyncio
import sqlite3
import time
from unittest import mock

import pytest
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract
from cockpit.history import MessageLog
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import BotNotRouted, UnknownBot, create_app

from .conftest import FIXED_EPOCH, FIXED_LOG_ID, check_fixture, fixed_clock, run

BOTS = [contract.bot("otto", "Otto", is_default=True), contract.bot("rose", "Rose")]


class ScriptedBridge:
    """Accepts a text the way the adapter does: echo it on the stream, then 'hand it to the bot'."""

    def __init__(self, hub: EventHub):
        self.hub = hub
        self.sent: list[tuple[str, str, str]] = []
        self.gate: asyncio.Event | None = None  # when set, send_text waits on it before echoing
        self.fail_with: Exception | None = None  # when set, send_text raises it (after the gate)
        self.fail_once = False  # clear fail_with after it has been raised once
        self.attempts = 0

    async def list_bots(self):
        return BOTS

    async def send_text(self, bot_id, text, client_message_id, kind=contract.DEFAULT_MESSAGE_KIND):
        if bot_id not in {b["id"] for b in BOTS}:
            raise UnknownBot(bot_id)
        self.attempts += 1
        if self.gate is not None:
            await self.gate.wait()
        if self.fail_with is not None:
            error = self.fail_with
            if self.fail_once:
                self.fail_with = None
            raise error
        self.sent.append((bot_id, text, client_message_id))
        self.hub.publish(bot_id, contract.MESSAGE_USER, {
            "message_id": client_message_id, "client_message_id": client_message_id, "text": text, "kind": kind})
        return {"client_message_id": client_message_id, "message_id": client_message_id}


def auth(key):
    return {"Authorization": f"Bearer {key}"}


class Rig:
    """A plugin over one history file; ``restart()`` is a gateway restart on the same file."""

    def __init__(self, tmp_path):
        self.tmp_path = tmp_path
        self.keys = DeviceKeyStore(tmp_path / "devices.json")
        self.key = self.keys.issue("radio-test")
        self.history_path = tmp_path / "history.db"
        self.start()

    def start(self):
        self.hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH, log=MessageLog(self.history_path, log_id=FIXED_LOG_ID))
        self.bridge = ScriptedBridge(self.hub)
        self.app = create_app(self.bridge, self.keys, self.hub, heartbeat_seconds=0.2)

    def restart(self):
        self.hub.log.close()
        self.start()

    async def client(self):
        client = TestClient(TestServer(self.app))
        await client.start_server()
        return client

    def reply(self, bot, message_id, text, *, complete=True):
        """What the adapter publishes for one bot message."""
        self.hub.publish(bot, contract.MESSAGE_DELTA, {
            "message_id": message_id, "turn_id": "t1", "role": "assistant", "text": text, "delta": text})
        if complete:
            self.hub.publish(bot, contract.MESSAGE_COMPLETED, {
                "message_id": message_id, "turn_id": "t1", "role": "assistant", "text": text})


def _talk(rig: Rig):
    """Two exchanges with Otto, one with Rose."""
    for n, (user, bot) in enumerate([("first question", "first answer"), ("second question", "second answer")], 1):
        rig.hub.publish("otto", contract.MESSAGE_USER, {
            "message_id": f"c{n}", "client_message_id": f"c{n}", "text": user,
            "kind": "voice_turn" if n == 2 else "text"})  # one voice turn, so the fixture shows one
        rig.reply("otto", f"m{n}", bot)
    rig.hub.publish("rose", contract.MESSAGE_USER, {"message_id": "r1", "client_message_id": "r1", "text": "hello Rose"})


async def _get(client, rig, path):
    resp = await client.get(f"/cockpit/v0/bots/{path}", headers=auth(rig.key))
    return resp.status, await resp.json()


# History pages -------------------------------------------------------------------------------

def test_history_pages_walk_back_through_one_bots_conversation(tmp_path):
    rig = Rig(tmp_path)
    _talk(rig)

    async def go():
        client = await rig.client()
        try:
            newest = await _get(client, rig, "otto/history?limit=3")
            older = await _get(client, rig, f"otto/history?limit=3&before={newest[1]['next_before']}")
            return newest, older
        finally:
            await client.close()

    (status, newest), (status2, older) = run(go())
    assert status == status2 == 200
    # The newest page holds the last three messages, oldest first; Rose's message is not Otto's.
    assert [m["text"] for m in newest["messages"]] == ["first answer", "second question", "second answer"]
    assert [m["role"] for m in newest["messages"]] == ["assistant", "user", "assistant"]
    assert all(m["complete"] for m in newest["messages"])
    assert newest["messages"][1]["client_message_id"] == "c2"
    assert newest["bot"] == "otto" and newest["epoch"] == FIXED_EPOCH
    # The older page continues exactly where the newest stopped and ends the conversation.
    assert [m["text"] for m in older["messages"]] == ["first question"]
    assert older["next_before"] is None
    positions = [m["position"] for m in older["messages"] + newest["messages"]]
    assert positions == sorted(positions) and len(set(positions)) == 4
    check_fixture("history-newest-page.json", newest)
    check_fixture("history-oldest-page.json", older)


def test_a_message_still_streaming_is_in_history_as_incomplete_and_completes_in_place(tmp_path):
    rig = Rig(tmp_path)
    rig.hub.publish("otto", contract.MESSAGE_USER, {"message_id": "c1", "client_message_id": "c1", "text": "hi"})
    rig.reply("otto", "m1", "Hi the", complete=False)

    async def go():
        client = await rig.client()
        try:
            during = await _get(client, rig, "otto/history")
            rig.reply("otto", "m1", "Hi there, Burooj!")
            after = await _get(client, rig, "otto/history")
            return during[1], after[1]
        finally:
            await client.close()

    during, after = run(go())
    assert [(m["text"], m["complete"]) for m in during["messages"]] == [("hi", True), ("Hi the", False)]
    assert [(m["text"], m["complete"]) for m in after["messages"]] == [("hi", True), ("Hi there, Burooj!", True)]
    assert len(after["messages"]) == 2


def test_a_late_partial_does_not_reopen_a_completed_message(tmp_path):
    rig = Rig(tmp_path)
    rig.reply("otto", "m1", "Hi there, Burooj!")
    rig.reply("otto", "m1", "Hi the", complete=False)  # a replayed or reordered partial

    async def go():
        client = await rig.client()
        try:
            return (await _get(client, rig, "otto/history"))[1]
        finally:
            await client.close()

    assert [(m["text"], m["complete"]) for m in run(go())["messages"]] == [("Hi there, Burooj!", True)]


def test_a_later_complete_copy_replaces_an_earlier_one_as_it_does_on_the_phone(tmp_path):
    # Hermes Agent can complete one message twice (a preview edited to its final text). The phone
    # keeps the latest complete copy; a log that kept the first would set it back on the next page.
    rig = Rig(tmp_path)
    rig.reply("otto", "m1", "Hi there")
    rig.reply("otto", "m1", "Hi there, Burooj!")
    rig.reply("otto", "m1", "Hi the", complete=False)  # and a stale partial still never reopens it

    async def go():
        client = await rig.client()
        try:
            return (await _get(client, rig, "otto/history"))[1]
        finally:
            await client.close()

    assert [(m["text"], m["complete"]) for m in run(go())["messages"]] == [("Hi there, Burooj!", True)]


def test_a_deleted_message_leaves_history(tmp_path):
    rig = Rig(tmp_path)
    rig.reply("otto", "tool-progress", "working…", complete=False)
    rig.hub.publish("otto", contract.MESSAGE_DELETED, {"message_id": "tool-progress", "turn_id": "t1"})
    rig.reply("otto", "m1", "done")

    async def go():
        client = await rig.client()
        try:
            return (await _get(client, rig, "otto/history"))[1]
        finally:
            await client.close()

    assert [m["text"] for m in run(go())["messages"]] == ["done"]


def test_history_survives_a_gateway_restart(tmp_path):
    rig = Rig(tmp_path)
    _talk(rig)
    rig.restart()

    async def go():
        client = await rig.client()
        try:
            return (await _get(client, rig, "otto/history"))[1]
        finally:
            await client.close()

    assert [m["text"] for m in run(go())["messages"]] == [
        "first question", "first answer", "second question", "second answer"]


def test_bad_history_requests_are_refused_and_the_route_needs_a_key(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            out = {}
            for name, path in [("limit_text", "otto/history?limit=lots"), ("limit_zero", "otto/history?limit=0"),
                               ("before_text", "otto/history?before=yesterday"), ("unknown", "nobody/history")]:
                out[name] = await _get(client, rig, path)
            out["capped"] = await _get(client, rig, "otto/history?limit=100000")
            out["no_key"] = (await client.get("/cockpit/v0/bots/otto/history")).status
            return out
        finally:
            await client.close()

    out = run(go())
    assert [out[k][0] for k in ("limit_text", "limit_zero", "before_text")] == [400, 400, 400]
    assert out["unknown"][0] == 404 and out["unknown"][1]["error"]["code"] == "unknown_bot"
    assert out["capped"][0] == 200  # an over-large limit is clamped, not refused
    assert out["no_key"] == 401


# Idempotent sends ----------------------------------------------------------------------------

async def _send(client, rig, bot, text, cid):
    resp = await client.post(f"/cockpit/v0/bots/{bot}/messages", headers=auth(rig.key),
                             json={"text": text, "client_message_id": cid})
    return resp.status, await resp.json()


def test_sending_the_same_message_twice_reaches_the_bot_once(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            first = await _send(client, rig, "otto", "buy cat food", "c1")
            second = await _send(client, rig, "otto", "buy cat food", "c1")
            history = (await _get(client, rig, "otto/history"))[1]
            return first, second, history
        finally:
            await client.close()

    first, second, history = run(go())
    assert first[0] == 202 and "duplicate" not in first[1]
    # The retry is answered like the original, so the phone can stop retrying, and says so.
    assert second[0] == 202
    assert second[1] == {**first[1], "duplicate": True}
    assert rig.bridge.sent == [("otto", "buy cat food", "c1")]
    assert [m["text"] for m in history["messages"]] == ["buy cat food"]
    check_fixture("message-accepted-duplicate.json", second[1])


def test_a_retry_after_a_gateway_restart_still_reaches_the_bot_once(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            await _send(client, rig, "otto", "buy cat food", "c1")
        finally:
            await client.close()
        rig.restart()
        client = await rig.client()
        try:
            return await _send(client, rig, "otto", "buy cat food", "c1")
        finally:
            await client.close()

    retry = run(go())
    assert retry[0] == 202 and retry[1]["duplicate"] is True
    assert rig.bridge.sent == []  # the restarted bridge never saw it again


def test_two_requests_in_flight_together_reach_the_bot_once(tmp_path):
    rig = Rig(tmp_path)
    rig.bridge.gate = asyncio.Event()

    async def go():
        client = await rig.client()
        try:
            a = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.05)
            b = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.05)
            # The second copy is told nothing while the first is still being accepted.
            answered_early = b.done()
            rig.bridge.gate.set()
            return answered_early, await asyncio.gather(a, b)
        finally:
            await client.close()

    answered_early, results = run(go())
    assert not answered_early, "the duplicate was answered before the first copy was accepted"
    assert [r[0] for r in results] == [202, 202]
    assert sorted("duplicate" in r[1] for r in results) == [False, True]
    assert len(rig.bridge.sent) == 1


def test_the_same_id_with_different_text_is_a_conflict(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            await _send(client, rig, "otto", "buy cat food", "c1")
            return await _send(client, rig, "otto", "buy dog food", "c1")
        finally:
            await client.close()

    status, body = run(go())
    assert status == 409 and body["error"]["code"] == "idempotency_key_conflict"
    assert rig.bridge.sent == [("otto", "buy cat food", "c1")]
    check_fixture("idempotency-conflict.json", body)


def test_the_same_id_for_another_bot_is_a_different_message(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            await _send(client, rig, "otto", "hello", "c1")
            return await _send(client, rig, "rose", "hello", "c1")
        finally:
            await client.close()

    status, body = run(go())
    assert status == 202 and "duplicate" not in body
    assert [b for b, _t, _c in rig.bridge.sent] == ["otto", "rose"]


def test_a_failed_send_can_be_retried(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            refused = await _send(client, rig, "nobody", "hi", "c1")
            retried = await _send(client, rig, "otto", "hi", "c1")
            return refused, retried
        finally:
            await client.close()

    refused, retried = run(go())
    assert refused[0] == 404
    assert retried[0] == 202 and "duplicate" not in retried[1]


def test_an_idempotency_key_must_be_visible_ascii_of_sane_length(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            return [(await _send(client, rig, "otto", "hi", cid))[0] for cid in ("has space", "x" * 256, "naïve")]
        finally:
            await client.close()

    assert run(go()) == [400, 400, 400]
    assert rig.bridge.sent == []


def test_a_duplicate_arriving_while_the_first_copy_fails_is_not_told_it_was_accepted(tmp_path):
    rig = Rig(tmp_path)
    rig.bridge.gate = asyncio.Event()
    rig.bridge.fail_with = BotNotRouted("otto")

    async def go():
        client = await rig.client()
        try:
            a = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.05)
            b = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.05)
            rig.bridge.gate.set()
            results = await asyncio.gather(a, b)
            history = (await _get(client, rig, "otto/history"))[1]
            return results, history
        finally:
            await client.close()

    results, history = run(go())
    # Neither copy was accepted, so neither is told so: the phone keeps the message queued.
    assert [r[0] for r in results] == [503, 503]
    assert [r[1]["error"]["code"] for r in results] == ["bot_not_routed", "bot_not_routed"]
    assert history["messages"] == []


def test_a_duplicate_waiting_on_a_failed_first_copy_gets_its_own_attempt(tmp_path):
    rig = Rig(tmp_path)
    rig.bridge.gate = asyncio.Event()
    rig.bridge.fail_with = BotNotRouted("otto")
    rig.bridge.fail_once = True  # the route appears right after the first attempt fails

    async def go():
        client = await rig.client()
        try:
            a = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.05)
            b = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.05)
            rig.bridge.gate.set()
            return await asyncio.gather(a, b)
        finally:
            await client.close()

    first, second = run(go())
    assert first[0] == 503  # the first copy had already failed
    assert second[0] == 202 and "duplicate" not in second[1]  # the waiting copy was delivered, once
    assert rig.bridge.sent == [("otto", "buy cat food", "c1")]


def _slow_log_reads(rig: Rig, delay: float = 0.03) -> None:
    """Make the log's idempotency lookup yield to the event loop, as a real disk read does."""
    real = rig.hub.log.user_message

    async def slow(bot, client_message_id):
        await asyncio.sleep(delay)
        return await real(bot, client_message_id)

    rig.hub.log.user_message = slow


def test_copies_arriving_together_while_the_log_is_read_reach_the_bot_once(tmp_path):
    # Both copies pass the in-flight check before either has been recorded: the window is the
    # log lookup. Nothing may separate the check from claiming the slot.
    rig = Rig(tmp_path)
    _slow_log_reads(rig)

    async def go():
        client = await rig.client()
        try:
            return await asyncio.gather(*[_send(client, rig, "otto", "buy cat food", "c1") for _ in range(5)])
        finally:
            await client.close()

    results = run(go())
    assert rig.bridge.attempts == 1, "more than one copy reached the bridge"
    assert rig.bridge.sent == [("otto", "buy cat food", "c1")]
    assert [r[0] for r in results] == [202] * 5
    assert sorted("duplicate" in r[1] for r in results) == [False] + [True] * 4


def test_a_different_text_under_the_same_id_is_refused_while_the_log_is_read(tmp_path):
    rig = Rig(tmp_path)
    _slow_log_reads(rig)

    async def go():
        client = await rig.client()
        try:
            return await asyncio.gather(_send(client, rig, "otto", "buy cat food", "c1"),
                                        _send(client, rig, "otto", "buy dog food", "c1"))
        finally:
            await client.close()

    first, second = run(go())
    assert first[0] == 202
    assert second[0] == 409 and second[1]["error"]["code"] == "idempotency_key_conflict"
    assert rig.bridge.sent == [("otto", "buy cat food", "c1")]


def test_many_waiters_woken_by_a_failed_first_copy_retry_exactly_once(tmp_path):
    rig = Rig(tmp_path)
    _slow_log_reads(rig)
    rig.bridge.gate = asyncio.Event()
    rig.bridge.fail_with = BotNotRouted("otto")
    rig.bridge.fail_once = True  # the route appears right after the first attempt fails

    async def go():
        client = await rig.client()
        try:
            first = asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1"))
            await asyncio.sleep(0.15)  # the first copy is now inside the bridge
            waiters = [asyncio.ensure_future(_send(client, rig, "otto", "buy cat food", "c1")) for _ in range(5)]
            await asyncio.sleep(0.15)
            rig.bridge.gate.set()
            return await first, await asyncio.gather(*waiters)
        finally:
            await client.close()

    first, waiters = run(go())
    assert first[0] == 503  # the first copy failed
    # One failed attempt, then exactly one retry; the other waiters see its row and are told it is a duplicate.
    assert rig.bridge.attempts == 2, f"{rig.bridge.attempts} attempts reached the bridge"
    assert rig.bridge.sent == [("otto", "buy cat food", "c1")]
    assert [r[0] for r in waiters] == [202] * 5
    assert sorted("duplicate" in r[1] for r in waiters) == [False] + [True] * 4


def test_recording_while_the_log_is_closing_never_raises_into_the_event_stream(tmp_path):
    # close() sets the flag and then shuts the worker down, on another thread. A publish that read
    # the flag just before it flipped reaches submit() after the shutdown: the state is reproduced
    # here by shutting the worker down without the flag, which is what that interleaving leaves.
    log = MessageLog(tmp_path / "history.db")
    log._worker.shutdown(wait=True)
    event = contract.envelope(1, contract.MESSAGE_USER, "otto", {"message_id": "c1", "text": "hi"}, at="2026-12-13T00:00:00.000Z")
    log.record(event)  # must be dropped with a warning, not raise
    log._db.close()


# The log must not stall the gateway's event loop -----------------------------------------------

class SlowDisk:
    """A sqlite connection on a slow disk: every statement and commit takes a while."""

    def __init__(self, db, seconds):
        self._db, self._seconds = db, seconds

    def execute(self, *args):
        time.sleep(self._seconds)
        return self._db.execute(*args)

    def commit(self):
        time.sleep(self._seconds)
        return self._db.commit()

    def __getattr__(self, name):
        return getattr(self._db, name)


def test_writing_and_reading_the_log_leave_the_event_loop_free(tmp_path):
    """Hermes Agent's gateway runs every live bot on one event loop. Publishing an event and
    serving a history page both touch the log, and neither may hold the loop while the disk is slow."""
    rig = Rig(tmp_path)
    rig.hub.log._db = SlowDisk(rig.hub.log._db, 0.1)

    async def go():
        ticks = 0

        async def other_bots():
            nonlocal ticks
            while True:
                await asyncio.sleep(0.01)
                ticks += 1

        client = await rig.client()
        task = asyncio.ensure_future(other_bots())
        try:
            await asyncio.sleep(0.05)
            before = ticks
            started = time.monotonic()
            for n in range(3):
                rig.hub.publish("otto", contract.MESSAGE_DELTA, {
                    "message_id": "m1", "turn_id": "t1", "role": "assistant", "text": "x" * n, "delta": "x"})
            publishing = time.monotonic() - started
            ticks_while_reading = ticks
            status, page = await _get(client, rig, "otto/history")
            return publishing, ticks - ticks_while_reading, status, page, before
        finally:
            task.cancel()
            await client.close()

    publishing, ticks_during_read, status, page, _ = run(go())
    assert publishing < 0.1, f"publishing 3 events held the event loop for {publishing:.2f}s"
    assert ticks_during_read >= 10, f"the loop ran only {ticks_during_read} times while a page was read"
    # And the reader still sees what the writer queued before it.
    assert status == 200 and [m["text"] for m in page["messages"]] == ["xx"]


def test_a_history_page_never_misses_a_write_queued_before_it(tmp_path):
    rig = Rig(tmp_path)
    rig.hub.log._db = SlowDisk(rig.hub.log._db, 0.05)
    rig.hub.publish("otto", contract.MESSAGE_USER, {"message_id": "c1", "client_message_id": "c1", "text": "hi"})

    async def go():
        client = await rig.client()
        try:
            return await _send(client, rig, "otto", "hi", "c1")
        finally:
            await client.close()

    status, body = run(go())
    assert status == 202 and body["duplicate"] is True


# Smaller hardening of the history route and the log ---------------------------------------------

def test_before_must_be_a_position_that_can_exist(tmp_path):
    rig = Rig(tmp_path)

    async def go():
        client = await rig.client()
        try:
            return [(await _get(client, rig, f"otto/history?before={value}"))[0]
                    for value in ("0", "-5", "99999999999999999999")]
        finally:
            await client.close()

    assert run(go()) == [400, 400, 400]


def test_a_reply_cut_off_by_a_restart_is_closed_in_history_after_it(tmp_path):
    """Nothing will finish a reply the gateway was writing when it stopped, so history must not show it
    as still streaming for ever."""
    rig = Rig(tmp_path)
    rig.hub.publish("otto", contract.MESSAGE_USER, {"message_id": "c1", "client_message_id": "c1", "text": "hi"})
    rig.reply("otto", "m1", "You have", complete=False)
    rig.restart()

    async def go():
        client = await rig.client()
        try:
            return (await _get(client, rig, "otto/history"))[1]
        finally:
            await client.close()

    assert [(m["text"], m["complete"]) for m in run(go())["messages"]] == [("hi", True), ("You have", True)]


# Kind (T-232) --------------------------------------------------------------------------------

# T-210's table, verbatim from plugin/cockpit/history.py at bdd2192, before T-232 added ``kind``.
T210_SCHEMA = """
CREATE TABLE IF NOT EXISTS messages (
    position   INTEGER PRIMARY KEY AUTOINCREMENT,
    bot        TEXT    NOT NULL,
    message_id TEXT    NOT NULL,
    role       TEXT    NOT NULL,
    text       TEXT    NOT NULL,
    complete   INTEGER NOT NULL,
    created_at TEXT    NOT NULL,
    UNIQUE (bot, message_id)
);
CREATE INDEX IF NOT EXISTS messages_by_position ON messages (bot, position);
"""


def _row_count(path) -> int:
    with sqlite3.connect(str(path)) as db:
        return db.execute("SELECT COUNT(*) FROM messages").fetchone()[0]


def test_a_t210_database_is_migrated_in_place_and_its_rows_read_back_as_plain_messages(tmp_path):
    path = tmp_path / "history.db"
    with sqlite3.connect(str(path)) as old:
        old.executescript(T210_SCHEMA)
        old.execute(
            "INSERT INTO messages (bot, message_id, role, text, complete, created_at) VALUES "
            "('otto', 'c1', 'user', 'what time is it', 1, '2026-12-13T08:00:00.000Z'), "
            "('otto', 'm1', 'assistant', 'Half past nine.', 1, '2026-12-13T08:00:01.000Z')")
    rows_before = _row_count(path)

    log = MessageLog(path)
    log.close()
    log = MessageLog(path)  # a second start runs the migration again: it must change nothing
    log.close()

    with sqlite3.connect(str(path)) as db:
        columns = {row[1] for row in db.execute("PRAGMA table_info(messages)")}
    assert "kind" in columns, "history.db has no kind column after a start"
    assert _row_count(path) == rows_before == 2, "the migration lost or added rows"

    log = MessageLog(path)
    log.record(contract.envelope(3, contract.MESSAGE_USER, "otto",
                                 {"message_id": "c2", "client_message_id": "c2", "text": "and now",
                                  "kind": "voice_turn"}, at="2026-12-13T08:01:00.000Z"))
    page = run(log.page("otto"))
    log.close()
    # The two rows from before the migration read back as plain messages; the new voice turn keeps its kind.
    assert [(m["text"], m["kind"]) for m in page["messages"]] == [
        ("what time is it", "text"), ("Half past nine.", "text"), ("and now", "voice_turn")]


def test_history_pages_return_each_messages_kind_as_the_stream_sends_it(tmp_path):
    rig = Rig(tmp_path)
    rig.hub.publish("otto", contract.MESSAGE_USER, {
        "message_id": "c1", "client_message_id": "c1", "text": "what time is it", "kind": "voice_turn"})
    rig.reply("otto", "m1", "Half past nine.")
    rig.hub.publish("otto", contract.MESSAGE_USER, {
        "message_id": "c2", "client_message_id": "c2", "text": "thanks", "kind": "text"})
    rig.restart()  # the kind is stored, not just held in memory

    async def go():
        client = await rig.client()
        try:
            return (await _get(client, rig, "otto/history"))[1]
        finally:
            await client.close()

    page = run(go())
    assert [(m["text"], m["kind"]) for m in page["messages"]] == [
        ("what time is it", "voice_turn"), ("Half past nine.", "text"), ("thanks", "text")]


def test_a_duplicate_echoes_the_originals_kind_not_the_retrys(tmp_path):
    rig = Rig(tmp_path)

    async def send(client, text, cid, kind=None):
        body = {"text": text, "client_message_id": cid}
        if kind is not None:
            body["kind"] = kind
        resp = await client.post("/cockpit/v0/bots/otto/messages", headers=auth(rig.key), json=body)
        return resp.status, await resp.json()

    async def go():
        client = await rig.client()
        try:
            voice = await send(client, "what time is it", "v1", "voice_turn")
            voice_retry = await send(client, "what time is it", "v1")  # the retry leaves kind out
            typed = await send(client, "thanks", "t1")
            typed_retry = await send(client, "thanks", "t1", "voice_turn")
            return voice, voice_retry, typed, typed_retry
        finally:
            await client.close()

    voice, voice_retry, typed, typed_retry = run(go())
    assert voice[0] == 202 and voice[1]["kind"] == "voice_turn" and "duplicate" not in voice[1]
    assert voice_retry[0] == 202 and voice_retry[1]["duplicate"] is True
    assert voice_retry[1]["kind"] == "voice_turn", "the duplicate echoed the retry's kind, not the original's"
    assert typed[0] == 202 and typed[1]["kind"] == "text"
    assert typed_retry[0] == 202 and typed_retry[1]["duplicate"] is True
    assert typed_retry[1]["kind"] == "text", "the duplicate echoed the retry's kind, not the original's"
    # Each message reached the bot once, whatever kind its retry claimed.
    assert [(t, c) for _b, t, c in rig.bridge.sent] == [("what time is it", "v1"), ("thanks", "t1")]


# The log's id (T-229) --------------------------------------------------------------------------

def test_every_history_page_names_the_log_it_came_from(tmp_path):
    rig = Rig(tmp_path)
    _talk(rig)

    async def go():
        client = await rig.client()
        try:
            return await _get(client, rig, "otto/history?limit=3"), await _get(client, rig, "otto/history")
        finally:
            await client.close()

    (status, small), (_, whole) = run(go())
    assert status == 200
    assert small["log_id"] == whole["log_id"] == FIXED_LOG_ID
    assert rig.hub.log.log_id == FIXED_LOG_ID


def test_the_log_keeps_its_id_across_restarts_and_a_new_file_gets_another(tmp_path):
    path = tmp_path / "history.db"
    first = MessageLog(path)
    first_id = first.log_id
    first.close()
    again = MessageLog(path)
    assert again.log_id == first_id, "a restart must not change the log's id: phones would start over"
    again.close()

    path.unlink()
    recreated = MessageLog(path)
    recreated.close()
    assert recreated.log_id != first_id, "a recreated history.db is a different log: positions start over in it"
    assert len(first_id) >= 12


def test_a_t210_database_without_an_id_gets_one_and_keeps_it(tmp_path):
    path = tmp_path / "history.db"
    with sqlite3.connect(str(path)) as old:
        old.executescript(T210_SCHEMA)
        old.execute("INSERT INTO messages (bot, message_id, role, text, complete, created_at) VALUES "
                    "('otto', 'c1', 'user', 'hi', 1, '2026-12-13T08:00:00.000Z')")
    log = MessageLog(path)
    first_id = log.log_id
    log.close()
    log = MessageLog(path)
    assert log.log_id == first_id
    assert run(log.page("otto"))["log_id"] == first_id
    log.close()


def test_two_starts_racing_to_migrate_an_old_database_neither_crashes(tmp_path):
    """T-234: the column check and the ALTER are two steps, so a second process can add ``kind`` between
    them. Simulated here: the first start's column check runs, then another connection adds the column
    before the first start's ALTER. The first start must carry on, not die on "duplicate column name"."""
    path = tmp_path / "history.db"
    with sqlite3.connect(str(path)) as old:
        old.executescript(T210_SCHEMA)
        old.execute("INSERT INTO messages (bot, message_id, role, text, complete, created_at) VALUES "
                    "('otto', 'c1', 'user', 'what time is it', 1, '2026-12-13T08:00:00.000Z')")

    real_connect = sqlite3.connect
    rival_ran = []

    class RacingConnection(sqlite3.Connection):
        def execute(self, sql, *args):
            cursor = super().execute(sql, *args)
            if sql.startswith("PRAGMA table_info") and not rival_ran:
                rival_ran.append(True)
                cursor = list(cursor.fetchall())  # the first start has now read "no kind column"
                with real_connect(str(path)) as rival:  # ... and the other process migrates first
                    rival.execute("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'text'")
                return iter(cursor)
            return cursor

    def connect(*args, **kwargs):
        return real_connect(*args, factory=RacingConnection, **kwargs)

    with mock.patch("cockpit.history.sqlite3.connect", connect):
        log = MessageLog(path)  # must not raise sqlite3.OperationalError
    log.close()

    assert rival_ran, "the simulated rival never ran: the test is not exercising the race"
    with sqlite3.connect(str(path)) as db:
        columns = {row[1] for row in db.execute("PRAGMA table_info(messages)")}
    assert "kind" in columns and _row_count(path) == 1


def test_two_starts_racing_to_add_the_attachments_column_neither_crashes(tmp_path):
    """T-223 carries T-234's guard to its new column: a second process adds ``attachments`` between the first
    start's column check and its ALTER, and the first start carries on."""
    path = tmp_path / "history.db"
    with sqlite3.connect(str(path)) as old:
        old.executescript(T210_SCHEMA)
        old.execute("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'text'")  # a T-232 database
        old.execute("INSERT INTO messages (bot, message_id, role, text, complete, created_at) VALUES "
                    "('otto', 'c1', 'user', 'hello', 1, '2026-12-13T08:00:00.000Z')")

    real_connect = sqlite3.connect
    rival_ran = []

    class RacingConnection(sqlite3.Connection):
        def execute(self, sql, *args):
            cursor = super().execute(sql, *args)
            if sql.startswith("PRAGMA table_info") and not rival_ran:
                rival_ran.append(True)
                cursor = list(cursor.fetchall())  # the first start has now read "no attachments column"
                with real_connect(str(path)) as rival:  # ... and the other process migrates first
                    rival.execute("ALTER TABLE messages ADD COLUMN attachments TEXT NOT NULL DEFAULT '[]'")
                return iter(cursor)
            return cursor

    def connect(*args, **kwargs):
        return real_connect(*args, factory=RacingConnection, **kwargs)

    with mock.patch("cockpit.history.sqlite3.connect", connect):
        log = MessageLog(path)  # must not raise sqlite3.OperationalError
    log.close()

    assert rival_ran, "the simulated rival never ran: the test is not exercising the race"
    with sqlite3.connect(str(path)) as db:
        columns = {row[1] for row in db.execute("PRAGMA table_info(messages)")}
    assert "attachments" in columns and _row_count(path) == 1


def test_a_different_migration_error_is_not_swallowed(tmp_path):
    """Only "duplicate column name" is ignored; any other failure of the ALTER still surfaces."""
    from cockpit import history
    db = sqlite3.connect(":memory:")
    db.executescript(T210_SCHEMA)
    db.execute("PRAGMA query_only = ON")  # the ALTER now fails with "attempt to write a readonly database"
    with pytest.raises(sqlite3.OperationalError):
        history._migrate(db)


def test_two_starts_racing_to_name_a_log_neither_crashes_and_both_agree(tmp_path):
    """T-229 with T-234: the first start after this deploys finds no id in any existing history.db. Two plugin
    processes starting together must not crash one of them on the id's insert, and must serve the same id.
    Simulated: the first start has read "no id yet", then a rival finishes its whole start, then the first inserts."""
    path = tmp_path / "history.db"
    MessageLog(path).close()
    with sqlite3.connect(str(path)) as db:  # a pre-T-229 file: no id yet
        db.execute("DELETE FROM log_meta")
    real_connect = sqlite3.connect
    rival = []

    class RacingConnection(sqlite3.Connection):
        def execute(self, sql, *args):
            cursor = super().execute(sql, *args)
            if sql.startswith("SELECT value FROM log_meta") and not rival:
                rows = cursor.fetchall()  # this start has now read "no id yet"
                rival.append(None)
                with mock.patch("cockpit.history.sqlite3.connect", real_connect):
                    other = MessageLog(path)  # ... and another process finishes its start first
                rival[0] = other.log_id
                other.close()

                class Rows:
                    def fetchone(self):
                        return rows[0] if rows else None

                return Rows()
            return cursor

    def connect(*args, **kwargs):
        return real_connect(*args, factory=RacingConnection, **kwargs)

    with mock.patch("cockpit.history.sqlite3.connect", connect):
        log = MessageLog(path)  # must not raise sqlite3.IntegrityError
    assert rival and rival[0], "the simulated rival never ran: the test is not exercising the race"
    assert log.log_id == rival[0], "the two processes serve different log ids for one file"
    log.close()


# T-224: a reply to a voice message is a voice reply --------------------------------------------

def test_a_bots_reply_keeps_its_kind_in_history_so_a_phone_that_was_away_still_knows_it_was_spoken(tmp_path):
    rig = Rig(tmp_path)
    rig.hub.publish("otto", contract.MESSAGE_USER, {
        "message_id": "vm1", "client_message_id": "vm1", "text": "remind me", "kind": "voice_message"})
    for kind, message_id in ((contract.VOICE_REPLY, "m1"), (None, "m2")):
        data = {"message_id": message_id, "turn_id": "t1", "role": "assistant", "text": "ok " + message_id}
        if kind:
            data["kind"] = kind
        rig.hub.publish("otto", contract.MESSAGE_DELTA, {**data, "delta": data["text"]})
        rig.hub.publish("otto", contract.MESSAGE_COMPLETED, data)

    async def go():
        client = await rig.client()
        try:
            return await _get(client, rig, "otto/history")
        finally:
            await client.close()

    status, page = run(go())
    assert status == 200
    assert [(m["message_id"], m["role"], m["kind"]) for m in page["messages"]] == [
        ("vm1", "user", "voice_message"), ("m1", "assistant", "voice_reply"), ("m2", "assistant", "text")]
    rig.restart()  # the kind is in the file, not only in memory
    status, page = run(go())
    assert [m["kind"] for m in page["messages"]] == ["voice_message", "voice_reply", "text"]
