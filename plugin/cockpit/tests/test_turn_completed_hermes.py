"""A turn's ``turn.completed`` carries that turn's own id, also when a queued follow-up ran in its task (T-320).

Hermes Agent's runner drains a queued message inside the same processing task as the turn before it, and fires
the processing hooks for a drained message that has a message id. Before the fix the follow-up's completion hook
took the bot's turn id away first, so turn A's own ``turn.completed`` came last, after the whole chain, with
``turn_id: null``. A turn ends when its run ends: its ``turn.completed`` goes out then, under its own id, before
the next turn's ``turn.started``. Same stand-in runner and real ``handle_message`` as test_turn_stop_hermes.py."""

from __future__ import annotations

import asyncio

from .conftest import requires_hermes, run
from .test_turn_stop_hermes import _queue, _start, _wait, live  # noqa: F401  (the fixture)

pytestmark = requires_hermes


def _record(live):
    events = []
    live.hub.add_listener(lambda e: events.append(e) if e.get("type", "").startswith(("turn.", "message.")) else None)
    return events


def _turn_events(events):
    return [(e["type"], e["data"].get("turn_id"), e["data"].get("client_message_id")) for e in events
            if e["type"].startswith("turn.")]


def test_a_turn_without_a_follow_up_completes_once_under_its_own_id(live):
    events = _record(live)

    async def go():
        a = await _start(live, "otto", "a1")
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: any(e["type"] == "turn.completed" for e in events), "no turn.completed")
        return a

    a = run(go())
    assert _turn_events(events) == [("turn.started", a, "a1"), ("turn.completed", a, "a1")]


def test_a_hooked_follow_up_does_not_take_turn_a_completion_or_its_id(live):
    """B has a message id, so Hermes Agent's follow-up hooks give it its own turn. A's completion carries A's
    id and comes before B starts; B's carries B's; nothing is completed twice or without an id."""
    live.drains, live.drain_hooks = True, True
    events = _record(live)

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event, message_id="a2")
        turn_a.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        b = live._turn_ids["otto"]
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: sum(e["type"] == "turn.completed" for e in events) >= 2, "B did not complete")
        await asyncio.sleep(0.1)  # A's own completion hook comes last: it must add nothing
        return a, b

    a, b = run(go())
    assert _turn_events(events) == [("turn.started", a, "a1"), ("turn.completed", a, "a1"),
                                    ("turn.started", b, "a2"), ("turn.completed", b, "a2")]


def test_a_follow_up_without_a_message_id_leaves_turn_a_completed_under_its_own_id(live):
    """No hooks for B (a wake, a goal continuation): no turn of its own, and A is not left open for it."""
    live.drains, live.drain_hooks = True, False
    events = _record(live)

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event)
        turn_a.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: not live._turn_ids.get("otto") and any(e["type"] == "turn.completed" for e in events), "A did not complete")
        await asyncio.sleep(0.1)
        return a

    a = run(go())
    assert _turn_events(events) == [("turn.started", a, "a1"), ("turn.completed", a, "a1")]


def test_what_turn_a_had_open_is_completed_under_a_before_the_follow_up_starts(live):
    live.drains, live.drain_hooks = True, True
    events = _record(live)

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        await live.send("otto", "the partial reply")  # open until the turn ends
        _queue(live, turn_a.key, turn_a.event, message_id="a2")
        turn_a.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: sum(e["type"] == "turn.completed" for e in events) >= 2, "B did not complete")
        return a

    a = run(go())
    order = [(e["type"], e["data"].get("turn_id")) for e in events if e["type"] not in ("message.delta", "message.user")]
    assert order[:3] == [("turn.started", a), ("message.completed", a), ("turn.completed", a)], order
