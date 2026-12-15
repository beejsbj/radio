"""A turn's ``turn.completed`` carries that turn's own id, also when queued follow-ups ran in its task (T-320).

Hermes Agent's runner drains a queued message inside the same processing task as the turn before it, and fires the
processing hooks for a drained message that has a message id. Before the fix, the follow-up's own hooks took the
bot's turn id away first, so turn A's completion came last, after the whole chain, with ``turn_id: null``.

The order that matters (``gateway/run_turn.py``, mirrored by the stand-in runner of test_turn_stop_hermes.py): A's run
ends, the runner dequeues B, **delivers A's final reply**, fires B's start hook, runs B, and, as the recursion unwinds,
fires B's completion hook; A's own completion hook comes last. A turn must end after its reply and before the next
turn starts: when the next turn's start hook fires. The call engine reads a reply when ``turn.completed`` arrives and
ignores a message that has no turn id."""

from __future__ import annotations

import asyncio

from .conftest import requires_hermes, run
from .test_turn_stop_hermes import _queue, _start, _wait, live  # noqa: F401  (the fixture)

pytestmark = requires_hermes


def _record(live):
    events = []
    live.hub.add_listener(lambda e: events.append(e) if e.get("type", "").startswith(("turn.", "message.")) else None)
    return events


def _turns(events):
    return [(e["type"], e["data"].get("turn_id"), e["data"].get("client_message_id"), e["data"].get("outcome"))
            for e in events if e["type"].startswith("turn.")]


def _completed(events):
    return sum(e["type"] == "turn.completed" for e in events)


async def _run_chain(live, events, follow_ups):
    """Start A, queue ``follow_ups`` message ids one behind the other (each is queued when the one before it
    starts), let every turn end, and return the turn ids in order."""
    ids = [await _start(live, "otto", "a1")]
    turn = live.turns_by_bot["otto"]
    for number, message_id in enumerate(follow_ups):
        _queue(live, turn.key, turn.event, message_id=message_id)
        turn.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn, "the follow-up did not start")
        turn = live.turns_by_bot["otto"]
        ids.append(live._turn_ids["otto"])
    turn.release.set()
    await _wait(lambda: not live._turn_ids.get("otto") and _completed(events) >= len(ids), "the chain did not end")
    await asyncio.sleep(0.1)  # the outer completion hooks run last: they must add nothing
    return ids


def test_a_turn_without_a_follow_up_completes_once_under_its_own_id(live):
    events = _record(live)
    (a,) = run(_run_chain(live, events, []))
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success")]


def test_a_hooked_follow_up_does_not_take_turn_a_completion_or_its_id(live):
    live.drains, live.drain_hooks = True, True
    events = _record(live)
    a, b = run(_run_chain(live, events, ["a2"]))
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success"),
                              ("turn.started", b, "a2", None), ("turn.completed", b, "a2", "success")]


def test_a_chain_of_three_completes_each_turn_once_under_its_own_id(live):
    """Sonnet on #41, finding 2: the completion hooks nest, so A's own hook runs after B's and C's."""
    live.drains, live.drain_hooks = True, True
    events = _record(live)
    a, b, c = run(_run_chain(live, events, ["a2", "a3"]))
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success"),
                              ("turn.started", b, "a2", None), ("turn.completed", b, "a2", "success"),
                              ("turn.started", c, "a3", None), ("turn.completed", c, "a3", "success")]
    assert all(e["data"].get("turn_id") for e in events if e["type"] == "turn.completed"), "a null-id completion"


def test_a_failing_follow_up_reports_its_own_failure_and_a_still_completes_once(live):
    from gateway.platforms.event import ProcessingOutcome
    live.drains, live.drain_hooks = True, True
    live.follow_up_outcomes = [ProcessingOutcome.FAILURE]
    events = _record(live)
    a, b = run(_run_chain(live, events, ["a2"]))
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success"),
                              ("turn.started", b, "a2", None), ("turn.completed", b, "a2", "failure")]


def test_a_follow_up_without_a_message_id_runs_under_the_earlier_turn_which_completes_at_the_end(live):
    """No hooks for B (a wake, a goal continuation): no turn of its own, so nothing ends A earlier."""
    live.drains, live.drain_hooks = True, False
    events = _record(live)

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event)
        turn_a.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        await live.send("otto", "the wake's own words")
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: _completed(events) >= 1, "A did not complete")
        await asyncio.sleep(0.1)
        return a

    a = run(go())
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success")]
    assert [e["data"]["turn_id"] for e in events if e["type"] == "message.completed"] == [a]  # under A's id


def _voice_a_with_a_reply_delivered_after_the_dequeue(live, deliver):
    """A is a voice message; its partial reply is sent before the dequeue and its final reply is delivered after
    it (the real runner's ``_run_agent_deliver_first_response``), before B's start hook. ``deliver`` is the way."""
    live.drains, live.drain_hooks = True, True
    events = _record(live)

    async def go():
        await live.send_text("otto", "synthetic question", "a1", kind="voice_message")
        await _wait(lambda: live._turn_ids.get("otto"), "no turn started")
        a = live._turn_ids["otto"]
        turn_a = live.turns_by_bot["otto"]
        partial = (await live.send("otto", "A's partial")).message_id

        async def after_dequeue():
            await deliver(partial)

        live.after_dequeue = after_dequeue
        _queue(live, turn_a.key, turn_a.event, message_id="a2")
        turn_a.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn_a, "the follow-up did not start")
        b = live._turn_ids["otto"]
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: _completed(events) >= 2, "B did not complete")
        await asyncio.sleep(0.1)
        return a, b

    return events, run(go())


def _check_a_reply_comes_first(events, a, b):
    order = [(e["type"], e["data"].get("turn_id"), e["data"].get("kind"), e["data"].get("text"))
             for e in events if e["type"] in ("message.completed", "turn.started", "turn.completed")]
    assert order == [("turn.started", a, None, None),
                     ("message.completed", a, "voice_reply", "A's final answer"),
                     ("turn.completed", a, None, None),
                     ("turn.started", b, None, None),
                     ("turn.completed", b, None, None)], order
    # and the stream of A's text never carried a null id or lost the voice kind
    assert all(e["data"]["turn_id"] == a and e["data"].get("kind") == "voice_reply"
               for e in events if e["type"].startswith("message.") and e["data"].get("role") == "assistant"
               and e["data"]["text"].startswith("A's")), "A's reply lost its turn id or its voice kind"


def test_a_reply_edited_in_after_the_dequeue_still_belongs_to_a_and_arrives_before_a_completes(live):
    """Sonnet on #41, finding 1: ending A at the dequeue sent A's real answer after ``turn.completed`` with no turn id
    and no ``voice_reply`` kind, so a call lost it. A ends when B's start hook fires, which is after A's reply."""
    events, (a, b) = _voice_a_with_a_reply_delivered_after_the_dequeue(
        live, lambda partial: live.edit_message("otto", partial, "A's final answer", finalize=True))
    _check_a_reply_comes_first(events, a, b)


def test_a_reply_sent_in_after_the_dequeue_still_belongs_to_a_and_arrives_before_a_completes(live):
    async def deliver(partial):
        await live.delete_message("otto", partial)
        await live.send("otto", "A's final answer")

    events, (a, b) = _voice_a_with_a_reply_delivered_after_the_dequeue(live, deliver)
    order = [(e["type"], e["data"].get("turn_id"), e["data"].get("kind"))
             for e in events if e["type"] in ("turn.started", "turn.completed")
             or (e["type"] == "message.completed" and e["data"]["text"] == "A's final answer")]
    assert order == [("turn.started", a, None), ("message.completed", a, "voice_reply"), ("turn.completed", a, None),
                     ("turn.started", b, None), ("turn.completed", b, None)], order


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
        await _wait(lambda: _completed(events) >= 2, "B did not complete")
        return a

    a = run(go())
    order = [(e["type"], e["data"].get("turn_id")) for e in events if e["type"] not in ("message.delta", "message.user")]
    assert order[:3] == [("turn.started", a), ("message.completed", a), ("turn.completed", a)], order
