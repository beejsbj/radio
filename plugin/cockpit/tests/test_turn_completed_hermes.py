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

import pytest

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
    assert [e["data"]["outcome_confirmed"] for e in events if e["type"] == "turn.completed"] == [False, False, True]
    assert all(e["data"].get("turn_id") for e in events if e["type"] == "turn.completed"), "a null-id completion"


def test_a_failing_follow_up_reports_its_own_failure_and_a_still_completes_once(live):
    from gateway.platforms.event import ProcessingOutcome
    live.drains, live.drain_hooks = True, True
    live.follow_up_outcomes = [ProcessingOutcome.FAILURE]
    events = _record(live)
    a, b = run(_run_chain(live, events, ["a2"]))
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success"),
                              ("turn.started", b, "a2", None), ("turn.completed", b, "a2", "failure")]


def test_only_the_running_turn_can_lend_its_ids_to_cards(live):
    live.drains, live.drain_hooks = True, False

    async def publish(key):
        await live.send_exec_approval("otto", "echo timer", key, description="test timer", request_id=None)
        await live.send_clarify("otto", "How long?", ["Five", "Ten"], "timer-choice", key)

    async def go():
        timer = await _start(live, "otto", "timer")
        turn = live.turns_by_bot["otto"]
        await publish(turn.key)
        _queue(live, turn.key, turn.event)
        turn.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn, "the wake did not start")
        await publish(turn.key)
        live.turns_by_bot["otto"].release.set()
        await _wait(lambda: not live._turn_ids.get("otto"), "the wake did not finish")
        return timer

    timer = run(go())
    for kind in ("approval.requested", "question.asked"):
        original, wake = [e["data"] for e in live.hub.replay("otto") if e["type"] == kind]
        assert (original["turn_id"], original["client_message_id"]) == (timer, "timer")
        assert wake["turn_id"] is None and "client_message_id" not in wake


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


@pytest.mark.parametrize("own_reply, wake", [(False, True), (True, True), (True, False)])
def test_a_wake_cannot_supply_a_verified_hand_off_result(live, own_reply, wake):
    live.drains = True
    events = _record(live)
    client = "call-handoff-1"

    async def go():
        await live.send_text("otto", "check the route", client, kind="voice_turn")
        await _wait(lambda: "otto" in live.turns_by_bot, "the hand-off did not start")
        job = live.turns_by_bot["otto"]
        if own_reply:
            sent = await live.send("otto", "Route checked.")
            await live.edit_message("otto", sent.message_id, "Route checked.", finalize=True)
        if wake:
            _queue(live, job.key, job.event)
        job.release.set()
        if wake:
            await _wait(lambda: live.turns_by_bot["otto"] is not job, "the wake did not start")
            await live.send("otto", "Unrelated notice.")
            live.turns_by_bot["otto"].release.set()
        await _wait(lambda: _completed(events) == 1, "no hand-off completion")

    run(go())
    started, done = [e["data"] for e in events if e["type"].startswith("turn.")]
    assert started["client_message_id"] == done["client_message_id"] == client
    replies = [e["data"] for e in events if e["type"] == "message.completed"]
    assert [d["text"] for d in replies] == ["Route checked."] * own_reply + ["Unrelated notice."] * wake
    assert all(d["turn_id"] == started["turn_id"] == done["turn_id"] for d in replies)
    assert done["outcome"] == "success"
    assert done["outcome_confirmed"] is (not wake)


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
    assert [e["data"]["outcome_confirmed"] for e in events if e["type"] == "turn.completed"] == [False, True]
    assert order[:3] == [("turn.started", a), ("message.completed", a), ("turn.completed", a)], order


# The chain's last reply (Sonnet on #41, round 2) ----------------------------------------------------------------------

async def _voice_chain(live, events, follow_ups, replies=True):
    """A voice message A and hooked voice follow-ups. Each turn but the last gets its reply delivered after the
    dequeue; the last turn's reply is sent by the outer loop (``final_reply``), after every nested completion hook.
    Returns the turn ids."""
    for message_id in follow_ups:
        live._reply_forms.note(message_id, "voice_message")
    count = {"n": 0}

    async def after_dequeue():
        count["n"] += 1
        await live.send("otto", f"reply to turn {count['n']}")

    async def final_reply():
        await live.send("otto", f"final reply to turn {count['n'] + 1}")

    if replies:
        live.after_dequeue, live.final_reply = after_dequeue, final_reply
    await live.send_text("otto", "synthetic question", "a1", kind="voice_message")
    await _wait(lambda: live._turn_ids.get("otto"), "no turn started")
    ids = [live._turn_ids["otto"]]
    turn = live.turns_by_bot["otto"]
    for message_id in follow_ups:
        _queue(live, turn.key, turn.event, message_id=message_id)
        turn.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn, "the follow-up did not start")
        turn = live.turns_by_bot["otto"]
        ids.append(live._turn_ids["otto"])
    turn.release.set()
    await _wait(lambda: _completed(events) >= len(ids), "the chain did not end")
    await asyncio.sleep(0.2)
    return ids


def _replies_then_ends(events, ids):
    """For each turn: (its replies' turn ids and kinds, in order) must all come before its own turn.completed."""
    seen = []
    for e in events:
        if e["type"] == "message.completed" and e["data"]["text"].startswith(("reply", "final")):
            seen.append(("reply", e["data"]["text"], e["data"]["turn_id"], e["data"].get("kind")))
        elif e["type"] in ("turn.started", "turn.completed"):
            seen.append((e["type"], None, e["data"]["turn_id"], None))
    return seen


def test_the_last_turns_reply_comes_before_its_turn_completed_under_its_id_and_voice_kind(live):
    live.drains, live.drain_hooks = True, True
    events = _record(live)
    a, b = run(_voice_chain(live, events, ["a2"], True))
    assert _replies_then_ends(events, [a, b]) == [
        ("turn.started", None, a, None),
        ("reply", "reply to turn 1", a, "voice_reply"),
        ("turn.completed", None, a, None),
        ("turn.started", None, b, None),
        ("reply", "final reply to turn 2", b, "voice_reply"),
        ("turn.completed", None, b, None)]


def test_in_a_chain_of_three_every_turns_reply_comes_before_its_own_turn_completed(live):
    live.drains, live.drain_hooks = True, True
    events = _record(live)
    a, b, c = run(_voice_chain(live, events, ["a2", "a3"], True))
    assert _replies_then_ends(events, [a, b, c]) == [
        ("turn.started", None, a, None), ("reply", "reply to turn 1", a, "voice_reply"), ("turn.completed", None, a, None),
        ("turn.started", None, b, None), ("reply", "reply to turn 2", b, "voice_reply"), ("turn.completed", None, b, None),
        ("turn.started", None, c, None), ("reply", "final reply to turn 3", c, "voice_reply"), ("turn.completed", None, c, None)]


def test_a_single_turns_final_reply_from_the_outer_loop_comes_before_its_turn_completed(live):
    live.drains, live.drain_hooks = True, True
    events = _record(live)
    (a,) = run(_voice_chain(live, events, [], True))
    assert _replies_then_ends(events, [a]) == [
        ("turn.started", None, a, None), ("reply", "final reply to turn 1", a, "voice_reply"),
        ("turn.completed", None, a, None)]


def test_a_failing_last_turn_still_reports_its_own_failure_after_its_reply(live):
    from gateway.platforms.event import ProcessingOutcome
    live.drains, live.drain_hooks = True, True
    live.follow_up_outcomes = [ProcessingOutcome.FAILURE]
    events = _record(live)
    a, b = run(_voice_chain(live, events, ["a2"], True))
    assert [(e["type"], e["data"]["turn_id"], e["data"]["outcome"]) for e in events if e["type"] == "turn.completed"] == [
        ("turn.completed", a, "success"), ("turn.completed", b, "failure")]
    kinds = [(e["type"], e["data"]["turn_id"]) for e in events if e["type"] in ("message.completed", "turn.completed")
             and e["data"].get("turn_id") == b]
    assert kinds == [("message.completed", b), ("turn.completed", b)]


# The paths the review named as untested ------------------------------------------------------------------------------

def test_a_stop_that_dequeues_through_get_pending_message_does_not_end_the_turn(live):
    """``/stop`` (and the compression deferral) call ``get_pending_message`` too. It only retires the turn's ledger
    entry (T-301): it publishes no ``turn.completed`` and leaves the turn's reply under its id."""
    live.drains = False
    events = _record(live)

    async def go():
        a = await _start(live, "otto", "a1")
        turn_a = live.turns_by_bot["otto"]
        _queue(live, turn_a.key, turn_a.event, message_id="a2")
        live.get_pending_message(turn_a.key)  # what `/stop` does
        sent = await live.send("otto", "the reply while it winds down")
        turn_a.release.set()
        await _wait(lambda: _completed(events) >= 1, "A did not complete")
        return a, sent

    a, sent = run(go())
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success")]
    assert [e["data"]["turn_id"] for e in events if e["type"] == "message.completed"] == [a]


def test_a_turn_whose_completion_never_came_closes_without_confirming_its_outcome(live):
    """A start hook with no completion before it (a hook that errored): the stale turn is closed under its own id,
    where it used to be overwritten without a word."""
    from gateway.platforms.event import MessageEvent

    async def go():
        a_event = MessageEvent(text="a", source=live.build_source(chat_id="otto", chat_name="Otto", chat_type="dm",
                                                                    user_id="u", user_name="n"), message_id="s1")
        b_event = MessageEvent(text="b", source=a_event.source, message_id="s2")
        await live.on_processing_start(a_event)
        a = live._turn_ids["otto"]
        events = _record(live)
        await live.on_processing_start(b_event)
        return a, events

    a, events = run(go())
    assert [(e["type"], e["data"]["turn_id"], e["data"].get("outcome")) for e in events if e["type"] == "turn.completed"] \
        == [("turn.completed", a, "success")]

    assert not next(e for e in events if e["type"] == "turn.completed")["data"]["outcome_confirmed"]


def test_only_the_current_turns_hook_can_confirm_its_outcome(live):
    from gateway.platforms.event import MessageEvent, ProcessingOutcome

    async def go():
        source = live.build_source(chat_id="otto", chat_name="Otto", chat_type="dm", user_id="u", user_name="n")
        a, b, c = [MessageEvent(text=k, source=source, message_id=k) for k in "abc"]
        await live.on_processing_start(a)
        await live.on_processing_start(b)
        await live.on_processing_complete(b, ProcessingOutcome.FAILURE)
        await live.on_processing_start(c)
        # C never reported. Neither B's deferred failure nor A's success belongs to it.
        await live.on_processing_complete(a, ProcessingOutcome.SUCCESS)

    events = _record(live)
    run(go())
    assert [(d["client_message_id"], d["outcome"], d["outcome_confirmed"])
            for d in (e["data"] for e in events if e["type"] == "turn.completed")] == [
        ("a", "success", False), ("b", "failure", True), ("c", "success", False)]


@pytest.mark.parametrize("metadata", [{"job_id": "schedule"}, {"_interim_send": True}, {"non_conversational": True}])
def test_a_notice_and_its_edit_never_join_the_active_reply(live, metadata):
    from gateway.platforms.event import ProcessingOutcome

    async def go():
        messages = []

        async def capture(event):
            event._gateway_accepted = True
            messages.append(event)
        live.handle_message = capture
        await live.send_text("otto", "add milk", "job", kind="voice_turn")
        event, = messages
        await live.on_processing_start(event)
        notice = await live.send("otto", "Reminder", metadata=metadata)
        await live.edit_message("otto", notice.message_id, "Updated reminder", finalize=True)
        sent = await live.send("otto", "Added milk.", reply_to="job")
        await live.on_processing_complete(event, ProcessingOutcome.SUCCESS)
        return notice.message_id, sent.message_id

    events = _record(live)
    notice, own = run(go())
    completed = [e["data"] for e in events if e["type"] == "message.completed"]
    assert [d["text"] for d in completed if d["message_id"] == notice] == ["Reminder", "Updated reminder"]
    assert all(e["data"]["turn_id"] is None for e in events if e["data"].get("message_id") == notice)
    assert [d["turn_id"] for d in completed if d["message_id"] == own] == [events[-1]["data"]["turn_id"]]
    assert "verified_result_seq" not in events[-1]["data"]


@pytest.mark.parametrize("case", ["created", "rejected", "false_claim", "skipped", "wrong_turn", "wrong_bot",
                                  "wrong_client", "wrong_request", "unanchored", "wrong_anchor", "unavailable",
                                  "correction", "unanchored_edits", "anchored_edits", "deleted", "forged_metadata", "failed_run"])
def test_only_the_report_observed_at_the_destination_can_earn_the_sound(live, case):
    from dataclasses import replace
    from gateway.platforms.event import ProcessingOutcome
    from cockpit.adapter import DestinationResult

    events = _record(live)
    items = []
    observed = {}

    async def handle(event):
        event._gateway_accepted = True
        await live.on_processing_start(event)
        turn = live._turn_ids["otto"]
        # The synthetic destination owns the write and records its own outcome.
        # It never sees the reply the model is about to claim.
        if case not in ("skipped", "forged_metadata"):
            if case not in ("rejected", "false_claim"):
                items.append("milk")
            result = DestinationResult("otto", turn, "job", "add milk",
                                       "Added milk." if items else "The list rejected milk.")
            changes = {"wrong_turn": "turn_id", "wrong_client": "client_message_id",
                       "wrong_bot": "bot_id", "wrong_request": "request"}
            if case in changes:
                result = replace(result, **{changes[case]: "other"})
            observed[turn] = result
        live.result_for_turn = observed.get
        if case == "unavailable":
            def unavailable(_):
                raise TimeoutError
            live.result_for_turn = unavailable
        anchor = {"unanchored": None, "unanchored_edits": None, "wrong_anchor": "other"}.get(case, "job")
        text = "The list rejected milk." if case == "rejected" else "Added milk."
        sent = await live.send("otto", text, reply_to=anchor, metadata={"verified_result_seq": 3})
        if case.endswith("_edits"):
            await live.edit_message("otto", sent.message_id, "Checking.", finalize=True)
            await live.edit_message("otto", sent.message_id, "Added milk.", finalize=True)
        if case == "correction":
            await live.edit_message("otto", sent.message_id, "Added eggs.", finalize=True)
        if case == "deleted":
            await live.delete_message("otto", sent.message_id)
        await live.on_processing_complete(event, ProcessingOutcome.FAILURE if case == "failed_run" else ProcessingOutcome.SUCCESS)

    live.handle_message = handle
    run(live.send_text("otto", "add milk", "job", kind="voice_turn"))
    done, = [e["data"] for e in events if e["type"] == "turn.completed"]
    assert done["outcome_confirmed"]
    replies = [row for row in events if row["type"] == "message.completed"]
    if case.endswith("_edits"):
        assert [row["data"]["turn_id"] for row in replies] == [done["turn_id"]] * 2
    if case in ("created", "rejected", "anchored_edits"):
        words = replies[-1]
        assert words["data"]["turn_id"] == done["turn_id"]
        assert words["data"]["text"] == ("Added milk." if items else "The list rejected milk.")
        assert done["verified_result_seq"] == words["seq"]
    else:
        assert "verified_result_seq" not in done
    if case == "false_claim":
        assert not items
        assert any(e["type"] == "message.completed" and e["data"]["text"] == "Added milk." for e in events)
