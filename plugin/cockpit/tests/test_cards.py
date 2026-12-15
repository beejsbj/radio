"""Tool lines, approval cards and question cards (T-222), with the real adapter inside a Hermes Agent
test setup: the gateway's own approval gate and clarify registry, and the base class's own
approval template. These tests record the fixtures the app's store tests load."""

from __future__ import annotations

import asyncio

import pytest

from .conftest import check_fixture, run
from .test_adapter_hermes import _client_for, _post_turns, adapter  # noqa: F401  (the adapter fixture)

from .conftest import requires_hermes

pytestmark = requires_hermes

SESSION_KEY = "agent:otto:cockpit:dm:otto"


def _start_turn(a, bot="otto"):
    from gateway.platforms.event import MessageEvent, MessageType
    source = a.build_source(chat_id=bot, chat_type="dm", user_id="burooj")
    return a.on_processing_start(MessageEvent(text="x", message_type=MessageType.TEXT, source=source,
                                              message_id="c1"))


def _stable(events):
    """Random ids pinned to stable ones, so the recorded fixture doesn't change from run to run."""
    import json
    text = json.dumps(events)
    seen: dict[str, str] = {}
    for e in events:
        for field in ("turn_id", "tool_id", "approval_id", "question_id", "message_id"):
            value = e["data"].get(field)
            if isinstance(value, str) and value.startswith(("t_", "tool_", "a_", "q_", "m_")) and value not in seen:
                prefix = value.split("_", 1)[0] + "_"
                seen[value] = f"{prefix}{sum(1 for v in seen if v.startswith(prefix)) + 1:016d}"
    for old, new in seen.items():
        text = text.replace(old, new)
    return json.loads(text)


# Tool lines -----------------------------------------------------------------------------------

def test_tool_start_and_finish_reach_the_stream_as_one_tool_line(adapter):  # noqa: F811
    """The gateway calls set_status_text from the agent's worker thread: a phrase when a tool starts,
    None when it finishes. Both must land on the bot's stream, in order, from that thread."""
    assert adapter.supports_status_text is True

    async def go():
        await _start_turn(adapter)
        # The agent's worker thread, as in gateway/run_turn_progress.py.
        await asyncio.to_thread(adapter.set_status_text, "otto", "is running touch /tmp/cockpit-t222…")
        await asyncio.to_thread(adapter.set_status_text, "otto", None)
        await asyncio.sleep(0.05)  # let the loop run what the thread handed it

    run(go())
    events = [e for e in adapter.hub.replay("otto") if e["type"].startswith("tool.")]
    assert [e["type"] for e in events] == ["tool.started", "tool.completed"]
    started, completed = events
    assert started["data"]["label"] == "is running touch /tmp/cockpit-t222…"
    assert started["data"]["tool_id"] == completed["data"]["tool_id"]
    assert started["data"]["turn_id"] == completed["data"]["turn_id"] is not None
    check_fixture("stream-tool-line.json", _stable(adapter.hub.replay("otto")))


def test_a_turn_ending_closes_a_tool_line_the_gateway_never_finished(adapter):  # noqa: F811
    async def go():
        from gateway.platforms.event import ProcessingOutcome
        await _start_turn(adapter)
        adapter.set_status_text("otto", "is searching the web…")  # on the loop itself this time
        await asyncio.sleep(0)
        await adapter.on_processing_complete(
            type("E", (), {"source": type("S", (), {"chat_id": "otto"})(), "message_id": "c1"})(),
            ProcessingOutcome.SUCCESS)

    run(go())
    types = [e["type"] for e in adapter.hub.replay("otto")]
    assert types.index("tool.completed") < types.index("turn.completed")


# Approval cards -------------------------------------------------------------------------------

def _pending_approval(command="rm -r /tmp/cockpit-t222"):
    """A real gateway approval waiting in the gate, as the terminal tool's guard leaves one."""
    from approval import gate
    from approval.gateway_wait import _ApprovalEntry
    from gateway.session_context import clear_session_vars, set_session_vars
    tokens = set_session_vars(platform="cockpit", chat_id="otto", user_id="burooj", session_key=SESSION_KEY)
    try:
        entry = _ApprovalEntry({"command": command, "description": "recursive delete",
                                "pattern_key": "recursive delete", "pattern_keys": ["recursive delete"]})
    finally:
        clear_session_vars(tokens)
    with gate._lock:
        gate._gateway_queues.setdefault(SESSION_KEY, []).append(entry)
    return entry


def _answer(adapter, path, body):  # noqa: F811
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            resp = await client.post(path, headers={"Authorization": f"Bearer {key}"}, json=body)
            return resp.status, await resp.json()
        finally:
            await client.close()

    return go()


def test_an_approval_request_becomes_a_card_and_its_tap_lets_the_run_go_on(adapter):  # noqa: F811
    entry = _pending_approval()

    async def go():
        await _start_turn(adapter)
        # The gateway's call: the base class builds the text and the choices, the adapter renders them.
        await adapter.send_exec_approval("otto", entry.data["command"], SESSION_KEY,
                                         description="recursive delete", request_id=entry.data["request_id"])
        card = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.requested"][0]
        approval_id = card["data"]["approval_id"]
        tap = await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "once"})
        again = await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "once"})
        other = await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "deny"})
        unknown = await _answer(adapter, "/cockpit/v0/bots/otto/approvals/a_nope", {"choice": "once"})
        await asyncio.sleep(0.05)
        return card, tap, again, other, unknown

    card, tap, again, other, unknown = run(go())
    data = card["data"]
    assert data["command"] == "rm -r /tmp/cockpit-t222"
    assert [c["choice"] for c in data["choices"]][0] == "once" and "deny" in [c["choice"] for c in data["choices"]]
    assert all(c["label"] for c in data["choices"])
    assert "rm -r /tmp/cockpit-t222" in data["text"]
    # The tap answered the gateway's own waiter: the bot's run goes on with "once".
    assert entry.event.is_set() and entry.result == "once"
    assert tap[0] == 200 and tap[1]["choice"] == "once" and "duplicate" not in tap[1]
    assert again[0] == 200 and again[1]["duplicate"] is True  # a retried tap is harmless
    assert other[0] == 409 and other[1]["error"]["code"] == "card_closed"
    assert unknown[0] == 404 and unknown[1]["error"]["code"] == "unknown_card"
    resolved = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.resolved"]
    assert [(e["data"]["choice"], e["data"]["outcome"]) for e in resolved] == [("once", "answered")]
    check_fixture("stream-approval.json", _stable([e for e in adapter.hub.replay("otto")
                                                   if e["type"].startswith(("turn.", "approval."))]))
    check_fixture("approval-answered.json", _stable([{"data": tap[1]}])[0]["data"])
    check_fixture("card-closed.json", other[1])


def test_a_spoken_line_while_a_card_waits_goes_in_as_text_so_the_busy_gateway_never_interrupts_the_wait(adapter):  # noqa: F811
    """T-218. In interrupt mode the busy gateway interrupts a run for a voice message, and an interrupted approval
    wait returns deny (approval/gateway_wait.py). A plain text message it steers into the run, or queues, and the
    wait goes on. So while one of Otto's cards is open his spoken lines go in as text, still literal words; once
    the card closes they are voice messages again. Typed text is unchanged throughout."""
    from gateway.platforms.event import MessageType
    entry = _pending_approval()

    async def ask():
        await _start_turn(adapter)
        await adapter.send_exec_approval("otto", entry.data["command"], SESSION_KEY,
                                         description="recursive delete", request_id=entry.data["request_id"])
        card = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.requested"][0]
        return card["data"]["approval_id"]

    approval_id = run(ask())
    _post_turns(adapter, [("yes", "v1", "voice_turn"), ("hang on", "vm1", "voice_message"), ("hi", "c1", None)])
    while_waiting = [(e.message_type, e.allow_gateway_control) for e in adapter.received[-3:]]

    status, _ = run(_answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "deny"}))
    assert status == 200
    _post_turns(adapter, [("thanks", "v2", "voice_turn")])
    after = adapter.received[-1]

    assert while_waiting == [(MessageType.TEXT, False), (MessageType.TEXT, False), (MessageType.TEXT, True)]
    assert (after.message_type, after.allow_gateway_control) == (MessageType.VOICE, False)


def test_an_approval_that_times_out_closes_its_card(adapter):  # noqa: F811
    from approval import gate
    entry = _pending_approval("rm -r /tmp/cockpit-t222-b")

    async def go():
        await _start_turn(adapter)
        await adapter.send_exec_approval("otto", entry.data["command"], SESSION_KEY,
                                         request_id=entry.data["request_id"])
        # What the waiter does when approvals.timeout passes: leave the queue and tell its observers.
        with gate._lock:
            gate._gateway_queues.get(SESSION_KEY, []).remove(entry)
        observers, entry.observers = entry.observers, []
        await asyncio.to_thread(lambda: [cb("timeout") for cb in observers])
        await asyncio.sleep(0.05)
        approval_id = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.requested"][0]["data"]["approval_id"]
        return await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "once"})

    late = run(go())
    resolved = [e["data"] for e in adapter.hub.replay("otto") if e["type"] == "approval.resolved"]
    assert [(d["choice"], d["outcome"]) for d in resolved] == [(None, "expired")]
    assert late[0] == 409 and late[1]["error"]["code"] == "card_closed"
    assert entry.result is None


def test_a_choice_the_card_did_not_offer_is_refused(adapter):  # noqa: F811
    entry = _pending_approval("rm -r /tmp/cockpit-t222-c")

    async def go():
        await adapter.send_exec_approval("otto", entry.data["command"], SESSION_KEY,
                                         request_id=entry.data["request_id"], allow_permanent=False)
        approval_id = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.requested"][0]["data"]["approval_id"]
        return await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "always"})

    status, body = run(go())
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert not entry.event.is_set()


def test_a_tap_the_gate_refuses_leaves_the_card_open_and_says_so(adapter, monkeypatch):  # noqa: F811
    """A profile can narrow who may answer (approvals.approvers). A refused tap is not an expiry: the
    approval is still pending, so the card stays open and the answer says why it was not taken."""
    import gateway.approval_actor as actor
    entry = _pending_approval("rm -r /tmp/cockpit-t222-d")

    async def go():
        await adapter.send_exec_approval("otto", entry.data["command"], SESSION_KEY,
                                         request_id=entry.data["request_id"])
        approval_id = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.requested"][0]["data"]["approval_id"]
        monkeypatch.setattr(actor, "may_answer", lambda *a, **k: False)
        refused = await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "once"})
        monkeypatch.undo()
        later = await _answer(adapter, f"/cockpit/v0/bots/otto/approvals/{approval_id}", {"choice": "deny"})
        await asyncio.sleep(0.05)
        return refused, later

    refused, later = run(go())
    assert refused[0] == 403 and refused[1]["error"]["code"] == "not_permitted"
    # Nothing said the card expired; the card still took the next, permitted answer.
    assert later[0] == 200 and entry.result == "deny"
    resolved = [e["data"] for e in adapter.hub.replay("otto") if e["type"] == "approval.resolved"]
    assert [(d["choice"], d["outcome"]) for d in resolved] == [("deny", "answered")]
    check_fixture("answer-not-permitted.json", refused[1])


def test_a_card_answers_only_on_its_own_bots_route(adapter):  # noqa: F811
    entry = _pending_approval("rm -r /tmp/cockpit-t222-e")

    async def go():
        await adapter.send_exec_approval("otto", entry.data["command"], SESSION_KEY,
                                         request_id=entry.data["request_id"])
        approval_id = [e for e in adapter.hub.replay("otto") if e["type"] == "approval.requested"][0]["data"]["approval_id"]
        as_rose = await _answer(adapter, f"/cockpit/v0/bots/rose/approvals/{approval_id}", {"choice": "once"})
        as_question = await _answer(adapter, f"/cockpit/v0/bots/otto/questions/{approval_id}", {"answer": "once"})
        return as_rose, as_question

    as_rose, as_question = run(go())
    assert as_rose[0] == 404 and as_rose[1]["error"]["code"] == "unknown_card"
    assert as_question[0] == 404 and as_question[1]["error"]["code"] == "unknown_card"
    assert not entry.event.is_set()
    assert not [e for e in adapter.hub.replay("rose") if e["type"].startswith("approval.")]


# Question cards -------------------------------------------------------------------------------

def test_a_question_becomes_a_card_with_unanswered_choices_and_a_tap_answers_it(adapter):  # noqa: F811
    from approval import clarify_gateway

    clarify_gateway.register("cl1", SESSION_KEY, "Which shift should I log today?",
                             ["Afternoon 12-5", "Evening 5-9", "Full day"])

    async def go():
        await _start_turn(adapter)
        await adapter.send_clarify("otto", "Which shift should I log today?",
                                   ["Afternoon 12-5", "Evening 5-9", "Full day"], "cl1", SESSION_KEY)
        card = [e for e in adapter.hub.replay("otto") if e["type"] == "question.asked"][0]
        tap = await _answer(adapter, f"/cockpit/v0/bots/otto/questions/{card['data']['question_id']}",
                            {"answer": "Evening 5-9"})
        return card, tap

    card, tap = run(go())
    assert card["data"]["text"] == "Which shift should I log today?"
    assert card["data"]["choices"] == ["Afternoon 12-5", "Evening 5-9", "Full day"]
    assert "answer" not in card["data"]  # nothing is chosen until Burooj taps
    assert tap[0] == 200 and tap[1]["answer"] == "Evening 5-9"
    entry = clarify_gateway._entries.get("cl1")
    assert entry is not None and entry.event.is_set() and entry.response == "Evening 5-9"
    answered = [e["data"] for e in adapter.hub.replay("otto") if e["type"] == "question.answered"]
    assert [(d["answer"], d["outcome"]) for d in answered] == [("Evening 5-9", "answered")]
    check_fixture("stream-question.json", _stable([e for e in adapter.hub.replay("otto")
                                                   if e["type"].startswith(("turn.", "question."))]))


def test_a_question_the_gateway_retires_closes_its_card(adapter):  # noqa: F811
    from approval import clarify_gateway
    clarify_gateway.register("cl2", SESSION_KEY, "Which one?", ["A", "B"])

    async def go():
        await adapter.send_clarify("otto", "Which one?", ["A", "B"], "cl2", SESSION_KEY)
        await adapter.retire_clarify_card("cl2", "timed out")

    run(go())
    answered = [e["data"] for e in adapter.hub.replay("otto") if e["type"] == "question.answered"]
    assert [(d["answer"], d["outcome"]) for d in answered] == [(None, "expired")]


def test_a_multi_select_question_takes_several_choices_in_one_answer(adapter):  # noqa: F811
    import json
    from approval import clarify_gateway
    clarify_gateway.register("cl3", SESSION_KEY, "Which regions?", ["eu-west", "us-east", "ap-south"], multi_select=True)
    clarify_gateway.register("cl4", SESSION_KEY, "Which one?", ["A", "B"])

    async def go():
        await adapter.send_clarify("otto", "Which regions?", ["eu-west", "us-east", "ap-south"], "cl3", SESSION_KEY)
        await adapter.send_clarify("otto", "Which one?", ["A", "B"], "cl4", SESSION_KEY)
        multi, single = [e["data"] for e in adapter.hub.replay("otto") if e["type"] == "question.asked"][-2:]
        url = f"/cockpit/v0/bots/otto/questions/{multi['question_id']}"
        one = await _answer(adapter, url, {"answer": "eu-west"})
        unknown = await _answer(adapter, url, {"answers": ["eu-west", "nope"]})
        empty = await _answer(adapter, url, {"answers": []})
        tap = await _answer(adapter, url, {"answers": ["eu-west", "ap-south"]})
        again = await _answer(adapter, url, {"answers": ["eu-west", "ap-south"]})
        many_on_single = await _answer(adapter, f"/cockpit/v0/bots/otto/questions/{single['question_id']}",
                                       {"answers": ["A", "B"]})
        return multi, one, unknown, empty, tap, again, many_on_single

    multi, one, unknown, empty, tap, again, many_on_single = run(go())
    assert multi["multi_select"] is True
    assert [one[0], unknown[0], empty[0], many_on_single[0]] == [400, 400, 400, 400]
    assert tap[0] == 200 and tap[1]["answers"] == ["eu-west", "ap-south"]
    assert again[0] == 200 and again[1]["duplicate"] is True
    # Hermes Agent's clarify tool reads a multi-select answer as a JSON array of the chosen labels.
    assert clarify_gateway._entries["cl3"].response == json.dumps(["eu-west", "ap-south"])
    answered = [e["data"] for e in adapter.hub.replay("otto") if e["type"] == "question.answered"]
    assert answered[-1]["answers"] == ["eu-west", "ap-south"] and answered[-1]["answer"] == "eu-west, ap-south"
    # The app's store test reads this multi-select card from the recording, as it reads stream-question.json.
    check_fixture("stream-question-multi.json", _stable([e for e in adapter.hub.replay("otto")
                                                         if e["type"].startswith("question.")
                                                         and e["data"]["question_id"] == multi["question_id"]]))


@pytest.mark.parametrize("path", ["/cockpit/v0/bots/otto/approvals/a_x", "/cockpit/v0/bots/otto/questions/q_x"])
def test_answer_routes_need_the_device_key(adapter, path):  # noqa: F811
    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            resp = await client.post(path, json={"choice": "once", "answer": "A"})
            return resp.status
        finally:
            await client.close()

    assert run(go()) == 401
