"""Stopping one bot turn by its id (T-301), against Hermes Agent's real adapter base class.

The gateway's own dispatch runs here (``BasePlatformAdapter.handle_message``, its session guards and
its per-session task); only the gateway runner's turn is a stand-in, which does what the real one's
interrupt monitor does: it watches ``has_pending_interrupt`` for its session and ends when it is set.
Nothing here starts a real bot turn, so nothing bills.

What the route may and may not do: it signals the one running turn the id names, through the public
adapter call Hermes Agent made for exactly this (``interrupt_session_activity``). It never sends
``/stop`` (which also ends the session's subagents and background processes), never cancels the
session's task or its queue, and never touches another bot's session."""

from __future__ import annotations

import asyncio
import logging

import pytest

from .conftest import check_fixture, requires_hermes, run
from .test_adapter_hermes import _build_adapter, _client_for

pytestmark = requires_hermes


class Turn:
    """One running stand-in turn: ends when interrupted, or when the test lets it finish."""

    def __init__(self, bot):
        self.bot = bot
        self.key = None
        self.text = None
        self.event = None
        self.release = asyncio.Event()
        self.interrupted = False
        self.ended = False


@pytest.fixture
def live(test_home, tmp_path):
    """An adapter that dispatches through Hermes Agent's real ``handle_message``."""
    adapter = _build_adapter(test_home, tmp_path)
    del adapter.handle_message  # the stub gateway: fall back to the class's real one
    adapter.turns_by_bot = {}
    adapter.sent_commands = []

    adapter.drains = False       # True: drain a queued follow-up inside the same call, as the real runner does
    adapter.drain_hooks = True   # and fire its processing hooks the way the real runner does for a drained message

    async def run_one(event):
        if (event.text or "").startswith("/"):
            adapter.sent_commands.append(event.text)
        turn = Turn(event.source.chat_id)
        adapter.turns_by_bot[turn.bot] = turn
        turn.text, turn.event = event.text, event
        key = turn.key = adapter._event_session_key(event)
        while not turn.release.is_set():
            if adapter.has_pending_interrupt(key):
                turn.interrupted = True
                break
            await asyncio.sleep(0.01)
        turn.ended = True
        return key

    adapter.after_dequeue = None  # an async callable run after a dequeue, before the follow-up's start hook (T-320)
    adapter.final_reply = None  # an async callable: the chain's last reply, which the outer loop sends after every nested hook
    adapter.follow_up_outcomes = []  # the outcomes the follow-ups' completion hooks get, in order (default: success)

    async def run_chain(event, key):
        """One turn and, after it, what is queued, as ``gateway/run_turn.py`` does: dequeue the session's pending
        message (``_dequeue_pending_event``), clear the guard so the next run is not interrupted, deliver the turn's
        own final reply (``after_dequeue``: the real runner does this after the dequeue and before the follow-up's
        start hook), fire the follow-up's start hook (``_run_followup_processing_hook``: only for a message with an
        id), run it, and, as the recursion unwinds, fire its completion hook. So hooks nest: with A, B and C the
        completion hooks run C, B, then A's own (the base class's) last."""
        from gateway.run import _dequeue_pending_event  # the runner's own helper, not the method it calls
        await run_one(event)
        if not adapter.drains:
            return
        pending = _dequeue_pending_event(adapter, key)
        if pending is None:
            return
        guard = adapter._active_sessions.get(key)
        if guard is not None:
            guard.clear()
        if adapter.after_dequeue is not None:
            await adapter.after_dequeue()
        hooked = adapter.drain_hooks and bool(getattr(pending, "message_id", None))
        if hooked:
            from gateway.run_turn_followup_ack import _run_followup_processing_hook
            await _run_followup_processing_hook(adapter, pending, "on_processing_start")
        await run_chain(pending, key)
        if hooked:
            from gateway.platforms.event import ProcessingOutcome
            outcome = adapter.follow_up_outcomes.pop(0) if adapter.follow_up_outcomes else ProcessingOutcome.SUCCESS
            await _run_followup_processing_hook(adapter, pending, "on_processing_complete", outcome)

    async def runner_turn(event):
        await run_chain(event, adapter._event_session_key(event))
        if adapter.final_reply is not None:
            # ``_process_message_background`` sends the merged final reply here: after the follow-ups' completion
            # hooks (they fired as the recursion unwound) and before the first turn's own completion hook.
            await adapter.final_reply()
        return None

    adapter._message_handler = runner_turn
    yield adapter
    adapter.hub.log.close()


async def _start(adapter, bot, cid):
    """Send a message and return the turn id the plugin gave its run, once the run is going."""
    await adapter.send_text(bot, "synthetic question", cid)
    for _ in range(300):
        if bot in adapter.turns_by_bot and adapter._turn_ids.get(bot):
            return adapter._turn_ids[bot]
        await asyncio.sleep(0.01)
    raise AssertionError(f"no turn started for {bot}")


async def _wait(predicate, what):
    for _ in range(300):
        if predicate():
            return
        await asyncio.sleep(0.01)
    raise AssertionError(what)


def _post_stop(adapter, bot, turn_id):
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            resp = await client.post(f"/cockpit/v0/bots/{bot}/turns/{turn_id}/stop",
                                     headers={"Authorization": f"Bearer {key}"})
            return resp.status, await resp.json()
        finally:
            await client.close()

    return run(go())


def test_stopping_turn_a_ends_it_and_leaves_turn_b_and_the_sessions_other_work_running(live):
    async def go():
        a = await _start(live, "otto", "a1")
        b = await _start(live, "rose", "b1")
        otto, rose = live.turns_by_bot["otto"], live.turns_by_bot["rose"]
        # Work that belongs to Otto's session but is not the turn: a queued message, a background task.
        from gateway.platforms.event import MessageEvent
        queued = MessageEvent(text="queued synthetic", source=otto.event.source, message_id="q1")
        live._pending_messages[otto.key] = queued
        background = asyncio.create_task(asyncio.sleep(60))
        live._background_tasks.add(background)
        session_task = live._session_tasks[otto.key]

        # The key the plugin signals is the one Hermes Agent's own dispatch guards: pinned here, because the
        # plugin reaches it through a protected method of the base class (see _turn_session_key).
        assert live._turn_ledger.lookup("otto", a) == ("running", otto.key) and otto.key in live._active_sessions

        stopped = await live.stop_turn("otto", a)
        await _wait(lambda: otto.ended, "turn A did not end")

        assert stopped == {"turn_id": a, "result": "stopping"}
        assert otto.interrupted
        assert not rose.interrupted and not rose.ended, "turn B was stopped"
        assert not live.has_pending_interrupt(rose.key)
        await _wait(lambda: live.turns_by_bot["otto"] is not otto, "Otto's queued message did not run next")
        assert live.turns_by_bot["otto"].text == "queued synthetic" and not live.turns_by_bot["otto"].interrupted
        assert not background.done(), "a background task was cancelled"
        assert not session_task.cancelled(), "the session's task was cancelled"
        assert live.sent_commands == [], "a /stop or other command was sent to the gateway"
        rose.release.set()
        live.turns_by_bot["otto"].release.set()
        background.cancel()
        return b

    run(go())


def test_the_route_never_uses_the_blunt_session_calls(live, monkeypatch):
    async def boom(*args, **kwargs):
        raise AssertionError("the stop route used a session-wide call")

    monkeypatch.setattr(type(live), "cancel_session_processing", boom)
    monkeypatch.setattr(type(live), "cancel_background_tasks", boom)

    async def go():
        a = await _start(live, "otto", "a1")
        await live.stop_turn("otto", a)
        await _wait(lambda: live.turns_by_bot["otto"].ended, "turn A did not end")

    run(go())


def test_stopping_a_finished_turn_is_a_no_op_and_leaves_the_next_turn_alone(live):
    async def go():
        a = await _start(live, "otto", "a1")
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: not live._turn_ids.get("otto"), "turn A did not finish")
        first = await live.stop_turn("otto", a)
        b = await _start(live, "otto", "a2")  # the next turn of the same bot, same session
        again = await live.stop_turn("otto", a)  # the old id, now that a new turn runs
        assert not live.turns_by_bot["otto"].interrupted, "the new turn was stopped through the old id"
        live.turns_by_bot["otto"].release.set()
        return first, again, b

    first, again, b = run(go())
    assert first["result"] == again["result"] == "already_finished"
    assert first["turn_id"] != b


def test_an_unknown_turn_is_refused_and_so_is_another_bots_turn(live):
    from cockpit.server import UnknownTurn

    async def go():
        a = await _start(live, "otto", "a1")
        with pytest.raises(UnknownTurn):
            await live.stop_turn("otto", "t_" + "0" * 16)
        with pytest.raises(UnknownTurn):
            await live.stop_turn("rose", a)  # Otto's turn, named under Rose
        assert not live.has_pending_interrupt(next(k for k in live._active_sessions if k.endswith(":otto")))
        live.turns_by_bot["otto"].release.set()

    run(go())


def test_a_turn_whose_session_cannot_be_signalled_is_unavailable_not_stopped(live):
    from cockpit.server import StopUnavailable

    async def go():
        a = await _start(live, "otto", "a1")
        live._active_sessions.clear()  # the gateway holds no guard for it: nothing to signal
        with pytest.raises(StopUnavailable):
            await live.stop_turn("otto", a)
        live.turns_by_bot["otto"].release.set()

    run(go())


def test_the_http_route_answers_with_the_contracts_shapes(live):
    key = live.keys.issue("radio-test")

    async def http():
        from aiohttp.test_utils import TestClient, TestServer
        from cockpit.server import create_app
        client = TestClient(TestServer(create_app(live, live.keys, live.hub)))
        await client.start_server()
        headers = {"Authorization": f"Bearer {key}"}
        try:
            a = await _start(live, "otto", "h1")
            stopping = await client.post(f"/cockpit/v0/bots/otto/turns/{a}/stop", headers=headers)
            await _wait(lambda: live.turns_by_bot["otto"].ended, "turn did not end")
            await _wait(lambda: not live._turn_ids.get("otto"), "turn did not close")
            finished = await client.post(f"/cockpit/v0/bots/otto/turns/{a}/stop", headers=headers)
            unknown = await client.post("/cockpit/v0/bots/otto/turns/t_0000000000000000/stop", headers=headers)
            no_bot = await client.post("/cockpit/v0/bots/nobody/turns/t_0000000000000000/stop", headers=headers)
            no_key = await client.post(f"/cockpit/v0/bots/otto/turns/{a}/stop")
            b = await _start(live, "otto", "h2")
            live._active_sessions.clear()
            unavailable = await client.post(f"/cockpit/v0/bots/otto/turns/{b}/stop", headers=headers)
            live.turns_by_bot["otto"].release.set()
            return {name: (r.status, await r.json()) for name, r in [
                ("stopping", stopping), ("finished", finished), ("unknown", unknown),
                ("no_bot", no_bot), ("no_key", no_key), ("unavailable", unavailable)]}, a, b
        finally:
            await client.close()

    out, a, b = run(http())
    assert out["stopping"] == (200, {"turn_id": a, "result": "stopping"})
    assert out["finished"] == (200, {"turn_id": a, "result": "already_finished"})
    assert out["unknown"][0] == 404 and out["unknown"][1]["error"]["code"] == "unknown_turn"
    assert out["no_bot"][0] == 404 and out["no_bot"][1]["error"]["code"] == "unknown_bot"
    assert out["no_key"][0] == 401
    assert out["unavailable"][0] == 503 and out["unavailable"][1]["error"]["code"] == "stop_unavailable"
    check_fixture("turn-stop-stopping.json", {**out["stopping"][1], "turn_id": "t_0123456789abcdef"})
    check_fixture("turn-stop-finished.json", {**out["finished"][1], "turn_id": "t_0123456789abcdef"})
    check_fixture("turn-unknown.json", out["unknown"][1])
    check_fixture("turn-stop-unavailable.json", out["unavailable"][1])


def test_the_log_names_the_bot_and_never_the_words(live, caplog):
    async def go():
        await live.send_text("otto", "my passport number is ABC123", "p1")
        for _ in range(300):
            if live._turn_ids.get("otto"):
                break
            await asyncio.sleep(0.01)
        await live.stop_turn("otto", live._turn_ids["otto"])
        await _wait(lambda: live.turns_by_bot["otto"].ended, "turn did not end")

    with caplog.at_level(logging.DEBUG):
        run(go())
    assert "passport" not in caplog.text and "ABC123" not in caplog.text


def test_the_hermes_agent_calls_the_route_stands_on_are_still_there():
    """The route uses the public ``interrupt_session_activity`` and ``has_pending_interrupt`` of the adapter
    base class, and its protected session-key builder. If a Hermes Agent update moves one, this says which."""
    from gateway.platforms.base import BasePlatformAdapter
    for name in ("interrupt_session_activity", "has_pending_interrupt", "_event_session_key"):
        assert callable(getattr(BasePlatformAdapter, name, None)), f"BasePlatformAdapter.{name} is gone"


# A queued follow-up runs inside the same processing task as the turn before it (T-301, round 2) ----------

def _queue(live, bot_key, event, **fields):
    """Park a follow-up the way the base class does for a busy session."""
    from gateway.platforms.event import MessageEvent
    queued = MessageEvent(text="queued synthetic", source=event.source, **fields)
    live._pending_messages[bot_key] = queued
    return queued


def test_a_stop_for_a_finished_turn_never_reaches_the_follow_up_that_runs_in_its_task(live):
    """The real runner drains a queued message inside turn A's own call. A message that carries no id gets no
    processing hooks, so no turn id of its own: stopping A's id, before or after A ends, must not interrupt it.
    This is the case the first version got wrong (it kept A marked running while the follow-up ran)."""
    live.drains, live.drain_hooks = True, False

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event)  # no message_id: an internal wake, a goal continuation
        turn_a.release.set()  # A finishes normally; the follow-up cascades inside the same call
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        follow_up = live.turns_by_bot["otto"]
        late = await live.stop_turn("otto", a)
        await asyncio.sleep(0.1)
        interrupted = follow_up.interrupted
        follow_up.release.set()
        return late, interrupted

    late, interrupted = run(go())
    assert late["result"] == "already_finished"
    assert not interrupted, "stopping A's id interrupted the follow-up that ran under it"


def test_stopping_a_turn_that_has_a_follow_up_queued_stops_that_turn_only(live):
    live.drains, live.drain_hooks = True, False

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event)
        first = await live.stop_turn("otto", a)
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        follow_up = live.turns_by_bot["otto"]
        again = await live.stop_turn("otto", a)  # A's id once more, now that the follow-up runs
        await asyncio.sleep(0.1)
        interrupted = follow_up.interrupted
        follow_up.release.set()
        return first, again, turn_a.interrupted, interrupted

    first, again, a_interrupted, follow_up_interrupted = run(go())
    assert first["result"] == "stopping" and a_interrupted
    assert again["result"] == "already_finished"
    assert not follow_up_interrupted, "the second stop for A interrupted the queued follow-up"


def test_a_follow_up_with_a_message_id_gets_its_own_turn_id_and_can_be_stopped_alone(live):
    """With the runner's hooks for a drained message, the follow-up is a turn of its own: its own id, its own
    ``turn.started``; stopping A's id never touches it, and its own id stops it."""
    live.drains, live.drain_hooks = True, True
    started = []
    live.hub.add_listener(lambda event: started.append(event) if event.get("type") == "turn.started" else None)

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event, message_id="a2")
        turn_a.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        follow_up = live.turns_by_bot["otto"]
        b = live._turn_ids["otto"]
        old = await live.stop_turn("otto", a)
        await asyncio.sleep(0.1)
        untouched = not follow_up.interrupted
        own = await live.stop_turn("otto", b)
        await _wait(lambda: follow_up.ended, "the follow-up did not stop")
        return a, b, old, untouched, own, follow_up.interrupted

    a, b, old, untouched, own, interrupted = run(go())
    assert a != b
    assert old["result"] == "already_finished" and untouched
    assert own == {"turn_id": b, "result": "stopping"} and interrupted
    assert [e["data"]["turn_id"] for e in started] == [a, b]


def test_a_stop_that_took_effect_says_idle_and_one_that_could_not_signal_does_not(live):
    from cockpit.server import StopUnavailable
    statuses = []
    live.hub.add_listener(lambda event: statuses.append(event["data"].get("state")) if event.get("type") == "status" else None)

    async def go():
        a = await _start(live, "otto", "a1")
        await live.send_typing("otto")  # the gateway's typing refresh: the bot is working
        live._active_sessions.clear()
        before = list(statuses)
        with pytest.raises(StopUnavailable):
            await live.stop_turn("otto", a)
        published = statuses[len(before):]
        live.turns_by_bot["otto"].release.set()
        return published

    published = run(go())
    assert published == [], f"a failed stop published {published}"


def test_a_stop_that_took_effect_tells_the_phone_the_bot_has_stopped_working(live):
    statuses = []
    live.hub.add_listener(lambda event: statuses.append(event["data"].get("state")) if event.get("type") == "status" else None)

    async def go():
        a = await _start(live, "otto", "a1")
        await live.send_typing("otto")
        before = list(statuses)
        await live.stop_turn("otto", a)
        return statuses[len(before):]

    assert run(go()) == ["idle"]
