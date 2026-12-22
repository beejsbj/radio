"""Queued replies on Direct, including the gateway's recursive runner and its final send (T-320)."""

from __future__ import annotations

import asyncio

import pytest

from .conftest import requires_hermes, run
from .test_turn_completed_hermes import _completed, _record, _turns
from .test_turn_stop_hermes import _queue, _start, _wait, live  # noqa: F401 (the fixture)

pytestmark = requires_hermes


@pytest.mark.parametrize("ledger, redirect", [("a2", None), (None, None), ("other", None), ("a2", "other")],
                         ids=["queued-final", "no-owner", "wrong-owner", "redirected"])
def test_direct_queued_final_uses_the_terminal_ledger_owner_only_for_the_outer_send(live, ledger, redirect):
    """Return text to the real outer adapter instead of sending an unanchored reply in the stand-in."""
    from gateway.platforms.base import _reply_anchor_for_event

    live.drains = True
    live._wants_auto_tts = lambda *args, **kwargs: False
    events, anchors = _record(live), []
    nested = live._message_handler

    async def reply(opener):
        await nested(opener)
        # Model run_turn.py's terminal ledger selection. It leaves reply routing on the opener.
        opener.ledger_message_id = ledger
        opener.reply_anchor_override = redirect
        anchors.append(_reply_anchor_for_event(opener))
        # The same anchor, bot, ledger and notify flag outside the final send are insufficient.
        await live.send("otto", "Earlier notice.", reply_to="a1", metadata={"notify": True})
        return "The train leaves at noon."

    live._message_handler = reply

    async def go():
        await live.send_text("otto", "Check the route", "a1", kind="voice_turn")
        await _wait(lambda: "otto" in live.turns_by_bot, "the opener did not start")
        turn = live.turns_by_bot["otto"]
        _queue(live, turn.key, turn.event, message_id="a2", message_type=turn.event.message_type,
               allow_gateway_control=False)
        turn.release.set()
        await _wait(lambda: live.turns_by_bot["otto"] is not turn, "the follow-up did not start")
        # Wait on the owner itself. The first delivery can still be importing gateway modules.
        owner, = live._session_tasks.values()
        live.turns_by_bot["otto"].release.set()
        await asyncio.wait_for(owner, timeout=30)
        assert _completed(events) == 2 and not live._active_sessions

    run(go())
    assert anchors == [redirect or "a1"]
    a, b = [e["data"]["turn_id"] for e in events if e["type"] == "turn.started"]
    assert a and b and a != b
    assert _turns(events) == [("turn.started", a, "a1", None), ("turn.completed", a, "a1", "success"),
                              ("turn.started", b, "a2", None), ("turn.completed", b, "a2", "success")]
    rows = [e["data"] for e in events if e["type"] == "message.completed"]
    assert [row["text"] for row in rows] == ["Earlier notice.", "The train leaves at noon."]
    assert rows[0]["turn_id"] is None
    assert "verified_result_seq" not in events[-1]["data"]
    assert rows[1]["turn_id"] == (b if ledger == "a2" and redirect is None else None)


@pytest.mark.parametrize("case", ["interleaved", "retired", "superseded", "changed-ledger", "late-redirect",
                                  "wrong-session", "copied-opener", "missing-hook", "failed-hook", "explicit-anchor",
                                  "advisory", "scheduled", "interim", "no-notify"])
def test_queued_final_cannot_lend_its_attribution_or_verify_a_hand_off(live, case):
    """Exercise the real ledger send. Interpose at the last hop, after any delivery bookkeeping."""
    from copy import copy
    from gateway.platforms.event import MessageEvent, ProcessingOutcome
    from cockpit.adapter import DestinationResult

    events = _record(live)
    send = live.send
    final = []

    async def go():
        source = live.build_source(chat_id="otto", chat_name="Otto", chat_type="dm", user_id="u", user_name="n")
        a, b, c = [MessageEvent(text=k, source=source, message_id=k) for k in "abc"]
        await live.on_processing_start(a)
        key = live._event_session_key(a)
        live._pending_messages[key] = b
        assert live.get_pending_message(key) is b
        await live.on_processing_start(b)
        turn = live._turn_ids["otto"]
        if case != "missing-hook":
            await live.on_processing_complete(b, ProcessingOutcome.FAILURE if case == "failed-hook"
                                              else ProcessingOutcome.SUCCESS)
        a.ledger_message_id = b.message_id
        text = "The train leaves at noon."
        observed = DestinationResult("otto", turn, b.message_id, b.text, text)
        live.result_for_turn = {turn: observed}.get

        async def interpose(chat_id, content, reply_to=None, metadata=None):
            if case == "interleaved":
                await asyncio.create_task(send(chat_id, content, reply_to=reply_to, metadata=metadata))
                await send(chat_id, "Other notice.", reply_to=reply_to, metadata=metadata)
                await send(chat_id, content, reply_to=reply_to, metadata=dict(metadata))
            elif case == "retired":
                live._pending_messages[key] = c
                assert live.get_pending_message(key) is c
            elif case == "superseded":
                await live.on_processing_start(c)
                await live.on_processing_complete(c, ProcessingOutcome.SUCCESS)
            elif case == "changed-ledger":
                a.ledger_message_id = c.message_id
            elif case == "late-redirect":
                a.reply_anchor_override = "other"
            result = await send(chat_id, content, reply_to=reply_to, metadata=metadata)
            final.append(result.message_id)
            if case == "interleaved":
                await send(chat_id, content, reply_to=reply_to, metadata=metadata)
            return result

        live.send = interpose
        flags = {"explicit-anchor": {"reply_to_message_id": "a"}, "advisory": {"non_conversational": True},
                 "scheduled": {"job_id": "schedule"}, "interim": {"_interim_send": True}, "no-notify": {"notify": False}}
        await live.send_final_ledgered(copy(a) if case == "copied-opener" else a,
                                      "other" if case == "wrong-session" else key, text,
                                      {"notify": True, **flags.get(case, {})}, reply_to="a")
        await live.on_processing_complete(a, ProcessingOutcome.SUCCESS)
        return turn

    turn = run(go())
    sent, = final
    rows = [e["data"] for e in events if e["type"] == "message.completed"]
    assert len(rows) == (5 if case == "interleaved" else 1)
    assert [(r["message_id"], r["turn_id"]) for r in rows if r["turn_id"] is not None] == (
        [(sent, turn)] if case == "interleaved" else [])
    assert all("verified_result_seq" not in e["data"] for e in events if e["type"] == "turn.completed")


@pytest.mark.parametrize("count, interrupted, stream",
                         [(2, False, False), (2, True, False), (3, False, False), (2, False, True), (2, True, True),
                          (2, False, "fresh"), (2, False, "unchanged"), (2, True, "early-close"),
                          (2, True, "between"), (2, True, "late-open"), (2, False, "signal-first"),
                          (2, False, "preamble"), (2, True, "preamble"), (2, True, "unflagged")],
                         ids=["two", "interrupted-opener", "three", "stream-finished", "stream-interrupted",
                              "late-stop-fresh", "late-stop-unchanged", "finish-before-dequeue",
                              "finish-before-follow-up", "send-before-follow-up", "stop-before-final",
                              "tool-then-final", "tool-then-interrupt", "without-adapter-signal"])
def test_queued_final_gateway_selects_the_last_direct_turn(live, monkeypatch, count, interrupted, stream):
    """Use the installed gateway's recursive hand-off and outer handler without constructing an agent."""
    import socket
    from contextlib import nullcontext
    from functools import partial
    from types import SimpleNamespace as Box

    errors = []

    def offline(*args, **kwargs):
        errors.append(AssertionError("unexpected network access"))
        raise errors[-1]

    monkeypatch.setattr(socket.socket, "connect", offline)
    monkeypatch.setattr(socket.socket, "connect_ex", offline)
    monkeypatch.setattr(socket, "getaddrinfo", offline)
    from gateway import run_turn, run_turn_setup_guard
    from gateway.platforms.base import _reply_anchor_for_event
    from gateway.platforms.event import MessageType
    from gateway.run import _dequeue_pending_event

    gateway = run_turn.GatewayTurnMixin
    events, calls, finals = _record(live), [], []
    inputs = [("a1", "Check the route"), ("a2", "Check the train"), ("a3", "Check the bus")][:count]
    answers = ["The route is open.", "The train leaves at noon.", "The bus leaves at two."]

    async def skip(*args, **kwargs):
        pass

    async def setup(runner, event, source, key, generation):
        # run_turn_prepare stamps the chain opener before the worker runs.
        event._hermes_run_generation = generation
        prepared = Box(history=[], message_text=event.text, context_prompt="", title_user_message=event.text,
                       persist_user_message=event.text, persist_user_timestamp=None, persist_user_display_kind=None,
                       persistence_owner="synthetic")
        return (source, Box(session_id="synthetic"), key, prepared, None, object(), (None, source)), None

    async def inbound(*, event, **kwargs):
        return event.text

    delivered = []

    async def earlier(text, *, event_message_id, text_already_delivered, **kwargs):
        delivered.append(text_already_delivered)
        if text_already_delivered:
            return True
        return (await live.send("otto", text, reply_to=event_message_id)).success

    async def streamed(turn):
        from gateway.stream_consumer import GatewayStreamConsumer, StreamConsumerConfig
        prefix = "The path from the old station over the river to the park will open again on"
        answers[0] = prefix + " Friday."
        config = StreamConsumerConfig(edit_interval=0.01, buffer_threshold=1, cursor="", transport="edit", chat_type="dm")
        consumer = GatewayStreamConsumer(adapter=live, chat_id="otto", config=config, metadata=None, on_before_finalize=None,
                                         initial_reply_to_id=turn["event_message_id"], run_still_current=lambda: True)
        task = asyncio.create_task(consumer.run())
        first = live._turn_ids["otto"]
        visible = asyncio.Event()
        progress = "Checking the route."
        preamble_seen = asyncio.Event()

        def on_delta(e):
            if e["type"] == "message.delta" and e["data"]["turn_id"] == first and prefix in e["data"]["text"]:
                visible.set()
            if e["type"] == "message.delta" and e["data"].get("text") == progress:
                preamble_seen.set()

        live.hub.add_listener(on_delta)
        try:
            if stream == "preamble":
                # A one-frame tool preamble can be sent without any edit at all.
                consumer.on_delta(progress)
                consumer.on_segment_break()
                await preamble_seen.wait()
            if stream in ("fresh", "unchanged") or (stream == "preamble" and not interrupted):
                # The worker already finished. The stream's final can be the first frame
                # or exactly match the last preview. No fallback send will replace it.
                consumer.on_delta(answers[0])
                if stream == "unchanged":
                    await visible.wait()
                    assert not any(e["type"] == "message.completed" for e in events)
                consumer.finish(answers[0])
                await task
                assert consumer.final_response_sent and consumer.delivered_final_matches(answers[0])
            elif stream != "late-open":
                consumer.on_delta(prefix)
                await visible.wait()
                assert not any(e["type"] == "message.completed" for e in events)
            return await queue(turn, 0, consumer, task)
        finally:
            if not task.done():
                task.cancel()
            await asyncio.gather(task, return_exceptions=True)

    async def agent(**turn):
        index = len(calls)
        calls.append((turn["inbound_message_id"], turn["event_message_id"], turn["message"], turn["message_type"]))
        if index == count - 1:
            return {"final_response": answers[index], "messages": []}
        if stream and index == 0:
            return await streamed(turn)
        return await queue(turn, index)

    async def queue(turn, index, consumer=None, task=None):
        result = {"final_response": answers[index], "messages": [], "interrupted": interrupted and index == 0}
        # Enter through Direct again while the real Base adapter still owns this session.
        cid, words = inputs[index + 1]
        await live.send_text("otto", words, cid, kind="voice_turn")
        if stream == "unflagged":
            # A busy-session interrupt can reach the worker directly, without
            # interrupt_session_activity setting the adapter's interrupt flag.
            assert not live.has_pending_interrupt(turn["session_key"])
            result.update(final_response="")
        elif consumer and interrupted:
            # Supply the same-session interrupt signal explicitly. The real gateway peeks
            # the still-pending input and notifies the synthetic worker before dequeue.
            key = turn["session_key"]
            await live.interrupt_session_activity(key, "otto")
            assert live.has_pending_interrupt(key)
            signals, seen = [], asyncio.Event()
            await gateway._run_agent_fire_pending_interrupt(
                runner, live, Box(interrupt=signals.append), turn["source"], key, seen, [None],
                log_context="fixture", log=lambda: None)
            assert signals == [words] and seen.is_set()
            result.update(interrupted=seen.is_set(), final_response="")
        if stream in ("fresh", "unchanged", "signal-first"):
            assert not result["interrupted"]
            assert (await live.stop_turn("otto", live._turn_ids["otto"]))["result"] == "stopping"
            assert live.has_pending_interrupt(turn["session_key"])
        if consumer and not task.done():
            if stream == "late-open":
                consumer.on_delta(answers[0].removesuffix(" Friday."))
            elif not interrupted:
                consumer.on_delta(" Friday.")
            if interrupted:
                consumer.finish()
            else:
                consumer.finish(answers[0])
            if stream in ("early-close", "unflagged", "preamble"):
                await task
                assert consumer.final_response_sent
        pending = _dequeue_pending_event(live, turn["session_key"])
        assert pending and pending.message_id == cid and not pending.allow_gateway_control
        if stream in ("between", "late-open", "signal-first"):
            # Let stream cleanup win the race with the runner settling its other senders.
            await task
            assert consumer.final_response_sent and live._turn_events["otto"].message_id == inputs[0][0]
        ctx = Box(**turn)
        ctx._interrupt_depth = turn.get("_interrupt_depth", 0)
        ctx._status_thread_metadata, ctx.stream_consumer_holder, ctx.mute_notification_reply = None, [consumer], False
        try:
            return await gateway._run_agent_queued_followup(runner, ctx, live, pending.text, pending, result, result, task)
        finally:
            # As in _run_agent, streaming cleanup follows the recursive return. The
            # uninterrupted path additionally waits before delivering A and starting B.
            if task:
                await gateway._await_stream_task(task)
                assert task.done() and not task.cancelled() and task.exception() is None

    async def shape(result, *args, **kwargs):
        return result["final_response"], False, result["messages"]

    async def preserve(result, response, entry, *args, **kwargs):
        return response, entry

    async def deliver(event, source, entry, key, generation, result, messages, response, *args):
        return response

    async def failed(error, *args):
        errors.append(error)

    # This object only supplies the specific collaborators needed by the two real
    # methods. No runner construction, tools, profile setup, persistence or model.
    runner = Box(
        _run_agent=agent, _MAX_INTERRUPT_DEPTH=4, _reply_anchor_for_event=_reply_anchor_for_event,
        _await_stream_task=gateway._await_stream_task, _busy_interrupt_text=lambda event: event.text,
        _session_key_for_source=live._source_session_key, _is_goal_continuation_event=lambda e: False,
        _prepare_profile_scoped_inbound_message_text=inbound, _pinned_channel_inputs=lambda k, p, s, **kw: (p, s),
        _persist_prompt_pins=skip, _refresh_agent_cache_message_count=skip, _follow_up_turn_scope=lambda *a: nullcontext(),
        _delivery_adapter_for=lambda s: live, _intake_adapter_for=lambda s: live, _deliver_queued_first_response=earlier,
        _run_agent_stream_confirmed_final_delivery=gateway._run_agent_stream_confirmed_final_delivery,
        _is_intentional_silence=lambda *a: False, _pop_post_delivery_callback=gateway._pop_post_delivery_callback,
        _hmwa_stop_typing_for_turn=skip, _is_session_run_current=lambda *a: True, _hmwa_shape_agent_response=shape,
        _usage_window_chat_wording=lambda r, text: text, _hmwa_prepend_reasoning=lambda r, text, *a: text,
        _hmwa_runtime_footer_line=lambda *a: None, _hmwa_post_turn_hooks=skip, _hmwa_agent_error_reply=failed,
        _hmwa_classify_turn_failure=lambda *a: (False, False, False), _hmwa_compression_exhaustion_reset=preserve,
        _hmwa_persist_turn_transcript=skip, _record_room_silence_decision=skip, _clear_session_env=lambda *a: None,
        _deliver_turn_response_then_limit_offer=deliver)
    runner._run_agent_deliver_first_response = partial(gateway._run_agent_deliver_first_response, runner)
    monkeypatch.setattr(run_turn_setup_guard, "run_preagent_setup", setup)
    monkeypatch.setattr(run_turn, "register_bubble_cleanup", lambda *a: None)

    async def handle(event):
        return await gateway._handle_message_with_agent(runner, event, event.source, live._event_session_key(event), 1)

    send = live.send_final_ledgered

    async def final(event, *args, **kwargs):
        finals.append((event.message_id, event.ledger_message_id, kwargs["reply_to"]))
        return await send(event, *args, **kwargs)

    live._message_handler = handle
    live._wants_auto_tts = lambda *args, **kwargs: False
    live.send_final_ledgered = final

    async def go():
        cid, words = inputs[0]
        await live.send_text("otto", words, cid, kind="voice_turn")
        # All nested turns belong to this one Base task. Wait for its cleanup
        # directly rather than polling during cold gateway imports.
        owner, = live._session_tasks.values()
        await owner
        if errors:
            raise errors[0]
        assert _completed(events) == count and not live._active_sessions, "chain unfinished"

    run(asyncio.wait_for(go(), timeout=30))
    assert calls == [(cid, cid, text, MessageType.VOICE) for cid, text in inputs]
    assert finals == [("a1", inputs[-1][0], "a1")]
    started = [e["data"] for e in events if e["type"] == "turn.started"]
    ids = [row["turn_id"] for row in started]
    assert [row["client_message_id"] for row in started] == [cid for cid, _ in inputs]
    assert len(set(ids)) == count and all(ids)
    if stream:
        ends = [e["data"] for e in events if e["type"] == "turn.completed"]
        assert [end["turn_id"] for end in ends] == ids
        assert all("verified_result_seq" not in end for end in ends)
        assert ends[1]["outcome_confirmed"] and ends[1]["outcome"] == "success"

        def before_end(turn):
            rows = []
            for event in events:
                if event["data"].get("turn_id") != turn:
                    continue
                if event["type"] == "turn.completed":
                    return rows
                if event["type"] == "message.completed":
                    rows.append(event["data"]["text"])

        assert before_end(ids[1]) == [answers[1]]
        first = before_end(ids[0])
        if interrupted:
            # Even unconfirmed v0 success can play a non-empty completed Direct reply.
            assert not (ends[0]["outcome"] == "success" and first and first[-1].strip()), "playable interrupted preview"
        else:
            assert delivered == [True]
            assert ends[0]["outcome"] == "success"
            assert first == (["Checking the route."] if stream == "preamble" else []) + [answers[0]]
        return
    expected = []
    for i, turn in enumerate(ids):
        expected.append(("turn.started", turn, None))
        if i or not interrupted:
            expected.append(("message.completed", turn, answers[i]))
        expected.append(("turn.completed", turn, None))
    assert [(e["type"], e["data"]["turn_id"], e["data"].get("text")) for e in events
            if e["type"] in ("turn.started", "message.completed", "turn.completed")] == expected
    ends = [e["data"] for e in events if e["type"] == "turn.completed"]
    assert [r["outcome_confirmed"] for r in ends] == [False] * (count - 1) + [True]
    assert all(r["outcome"] == "success" and "verified_result_seq" not in r for r in ends)


@pytest.mark.parametrize("case", ["owner", "different-task", "another-session", "wrong-generation",
                                  "missing-generation", "missing-stamp", "deleted", "third-turn"])
def test_only_the_earlier_delivery_path_can_release_a_queued_direct_stream(live, case):
    from gateway.platforms.event import ProcessingOutcome

    events, incoming = _record(live), []

    async def capture(event):
        event._gateway_accepted = True
        incoming.append(event)

    async def go():
        live.handle_message = capture
        for cid in "abc":
            await live.send_text("otto", "Check the route", cid, kind="voice_turn")
        a, b, c = incoming
        key = live._event_session_key(a)
        await live.on_processing_start(a)
        if case != "missing-stamp":
            a._hermes_run_generation = 7
        if case == "third-turn":
            await live.on_processing_start(b)
            running, pending = b, c
        else:
            running, pending = a, b
        first = live._turn_ids["otto"]
        reply = await live.send("otto", "Preview", reply_to=running.message_id,
                                metadata={"expect_edits": True, "reply_to_message_id": running.message_id})
        for text in ["Ready", "Ready", "Updated"]:
            await live.edit_message("otto", reply.message_id, text, finalize=True)
        if case == "deleted":
            await live.delete_message("otto", reply.message_id)
        assert not any(e["type"] == "message.completed" for e in events)
        live._pending_messages[key] = pending
        assert live.get_pending_message(key) is pending
        callback = object().__str__
        session = "unrelated" if case == "another-session" else key
        generation = {"wrong-generation": 6, "missing-generation": None}.get(case, 7)
        live.register_post_delivery_callback(session, callback, generation=generation)

        async def release():
            # Observe only the path. The original callback still belongs to the gateway.
            assert live.pop_post_delivery_callback(session, generation=generation) is callback
            assert session not in live._post_delivery_callbacks

        if case == "different-task":
            await asyncio.create_task(release())
        else:
            await release()
        await live.on_processing_start(pending)
        await live.on_processing_complete(pending, ProcessingOutcome.SUCCESS)
        await live.on_processing_complete(a, ProcessingOutcome.SUCCESS)
        assert not live._direct_follow_ups and not live._direct_streams
        return first

    first = run(go())
    rows = [e["data"] for e in events if e["type"] == "message.completed"]
    assert [(row["turn_id"], row["text"]) for row in rows] == (
        [] if case == "deleted" else [(first if case in ("owner", "third-turn") else None, "Updated")])
    assert all("verified_result_seq" not in e["data"] for e in events if e["type"] == "turn.completed")


def test_identical_final_edit_is_idempotent_but_a_changed_or_reopened_answer_still_closes(live):
    from gateway.platforms.event import ProcessingOutcome

    events = _record(live)

    async def go():
        incoming = []

        async def capture(event):
            event._gateway_accepted = True
            incoming.append(event)

        live.handle_message = capture
        await live.send_text("otto", "Check the route", "a", kind="voice_turn")
        await live.on_processing_start(incoming[0])
        mid = (await live.send("otto", "Checking", reply_to="a")).message_id
        for text, final in [("One", True), ("One", True), ("Two", True), ("More", False), ("Two", True)]:
            assert (await live.edit_message("otto", mid, text, finalize=final)).success
        await live.on_processing_complete(incoming[0], ProcessingOutcome.SUCCESS)

    run(go())
    assert [e["data"]["text"] for e in events if e["type"] == "message.completed"] == ["One", "Two", "Two"]


@pytest.mark.parametrize("case,expected", [
    ("interrupted", []), ("further-delta", []), ("final-edit", ["Final."]),
    ("earlier-final", ["Earlier."]), ("new-answer", ["Replacement."]), ("late-edit", []),
    ("no-signal", ["Draft"]), ("different-next", ["Draft"]), ("dequeue-only", ["Draft"]),
    ("voice-message", ["Draft"]), ("retired", ["Draft"]),
])
def test_only_the_interrupted_open_direct_preview_stays_incomplete(live, case, expected):
    """Vary the race at the adapter boundary. The real gateway chain above covers the signal and stream."""
    from gateway.platforms.event import ProcessingOutcome
    from cockpit.adapter import DestinationResult

    events, incoming = _record(live), []

    async def capture(event):
        event._gateway_accepted = True
        incoming.append(event)

    async def go():
        live.handle_message = capture
        await live.send_text("otto", "Check the route", "a", kind="voice_message" if case == "voice-message" else "voice_turn")
        await live.send_text("otto", "Add milk", "b", kind="voice_turn")
        await live.send_text("rose", "Check the list", "r", kind="voice_turn")
        a, b, rose = incoming
        await live.on_processing_start(a)
        first = live._turn_ids["otto"]
        await live.on_processing_start(rose)
        other = live._turn_ids["rose"]
        await live.send("rose", "List checked.", reply_to="r")
        if case == "earlier-final":
            old = await live.send("otto", "Earlier.", reply_to="a")
            await live.edit_message("otto", old.message_id, "Earlier.", finalize=True)
        draft = (await live.send("otto", "Draft", reply_to="a")).message_id
        key = live._event_session_key(a)
        live._active_sessions[key] = asyncio.Event()
        live._pending_messages[key] = b
        if case != "no-signal":
            assert (await live.stop_turn("otto", first))["result"] == "stopping"
            assert live.has_pending_interrupt(key)
        if case == "retired":
            live._turn_ledger.retire_session(key)
        assert live.get_pending_message(key) is b
        live._active_sessions[key].clear()
        assert not _completed(events)
        if case == "final-edit":
            await live.edit_message("otto", draft, "Final.", finalize=True)
        if case == "further-delta":
            await live.edit_message("otto", draft, "Still writing")
        if case == "new-answer":
            await live.send("otto", "Replacement.", reply_to="a")
        if case == "different-next":
            await live.send_text("otto", "Add milk", "c", kind="voice_turn")
            b = incoming[-1]
        second = None
        if case != "dequeue-only":
            await live.on_processing_start(b)
            second = live._turn_ids["otto"]
            if case == "late-edit":
                await live.edit_message("otto", draft, "Late.", finalize=True)
            observed = DestinationResult("otto", second, b.message_id, b.text, "Added milk.")
            live.result_for_turn = {second: observed}.get
            await live.send("otto", "Added milk.", reply_to=b.message_id)
            await live.on_processing_complete(b, ProcessingOutcome.SUCCESS)
        await live.on_processing_complete(a, ProcessingOutcome.SUCCESS)
        await live.on_processing_complete(rose, ProcessingOutcome.SUCCESS)
        live._active_sessions.pop(key)
        return first, second, other

    first, second, other = run(go())
    ends = [e["data"] for e in events if e["type"] == "turn.completed"]
    assert [e["turn_id"] for e in ends] == ([first, second, other] if second else [first, other])
    assert not ends[0]["outcome_confirmed"] and "verified_result_seq" not in ends[0]
    rows = [e for e in events if e["type"] == "message.completed" and e["data"]["turn_id"] is not None]
    assert [(r["data"]["turn_id"], r["data"]["text"]) for r in rows] == (
        [(first, text) for text in expected] + ([(second, "Added milk.")] if second else []) + [(other, "List checked.")])
    if case == "interrupted":
        # A stopped preview is still a chat row. It must not spin or become a Direct answer.
        from cockpit.history import MessageLog
        log = MessageLog()
        try:
            for event in events:
                log.record(event)
            messages = run(log.page("otto"))["messages"]
            assert [row["complete"] for row in messages if row["text"] == "Draft"] == [True]
        finally:
            log.close()
    if second:
        assert ends[1]["outcome_confirmed"] and ends[1]["verified_result_seq"] == rows[-2]["seq"]
