"""A correction's stop through the plugin (T-313), against Hermes Agent's real adapter base class.

Burooj changes a request while its run still goes; the call stops that run by its id (T-301's route) and says what
the stop did. A stand-in run can perform one synthetic effect. We count it independently of what the caller
hears. Four cases through the HTTP route:

- stopped before its effect: ``stopping``, and the effect never happens;
- stopped with a tool already in flight: the effect can commit after the signal, even if the turn ends cancelled;
- already finished, its effect done: ``already_finished``, and the stop does nothing more;
- not known (the gateway holds no guard to signal): 503 ``stop_unavailable``, the run goes on and its effect happens.

In each the route does one thing only: no second run, nothing queued, no ``/stop``, no retry. Synthetic data only;
nothing bills."""

from __future__ import annotations

import asyncio

import pytest

from .conftest import requires_hermes, run
from .test_adapter_hermes import _client_for
from .test_turn_stop_hermes import _start, _wait, live  # noqa: F401  (``live`` is the fixture)

pytestmark = requires_hermes


def _job(adapter, bot, effects):
    """The test chooses when the effect may run, independent of HTTP startup time."""
    turn = adapter.turns_by_bot[bot]
    release = asyncio.Event()

    async def work():
        await release.wait()
        if not turn.interrupted and not adapter.has_pending_interrupt(turn.key):
            effects[bot] = effects.get(bot, 0) + 1
            turn.release.set()

    return turn, release, asyncio.create_task(work())


async def _stop(adapter, bot, turn_id):
    key = adapter.keys.issue("radio-test")
    client = _client_for(adapter)
    await client.start_server()
    try:
        resp = await client.post(f"/cockpit/v0/bots/{bot}/turns/{turn_id}/stop",
                                 headers={"Authorization": f"Bearer {key}"})
        return resp.status, await resp.json()
    finally:
        await client.close()


def _one_run_only(adapter, turn):
    assert adapter.sent_commands == [], "a /stop or other command went to the gateway"
    assert turn.key not in adapter._pending_messages, "something was queued after the run"
    assert adapter.turns_by_bot["otto"] is turn, "a second run started"


def test_a_stop_before_the_effect_stops_it_and_the_effect_never_happens(live):  # noqa: F811
    effects = {}

    async def go():
        turn_id = await _start(live, "otto", "c1")
        turn, release, work = _job(live, "otto", effects)
        answer = await _stop(live, "otto", turn_id)
        await _wait(lambda: turn.ended, "the run did not end")
        release.set()
        await work
        _one_run_only(live, turn)
        return answer, turn_id, turn

    answer, turn_id, turn = run(go())
    assert answer == (200, {"turn_id": turn_id, "result": "stopping"})
    assert turn.interrupted
    assert effects == {}, "the stopped run did its effect"


def test_a_stop_after_the_run_finished_is_already_finished_and_changes_nothing(live):  # noqa: F811
    effects = {}

    async def go():
        turn_id = await _start(live, "otto", "c2")
        turn, release, work = _job(live, "otto", effects)
        release.set()
        await work
        await _wait(lambda: not live._turn_ids.get("otto"), "the run did not finish")
        answer = await _stop(live, "otto", turn_id)
        _one_run_only(live, turn)
        return answer, turn_id, turn

    answer, turn_id, turn = run(go())
    assert answer == (200, {"turn_id": turn_id, "result": "already_finished"})
    assert not turn.interrupted
    assert effects == {"otto": 1}, "done once, and the stop neither undid it nor did it again"


def test_a_stop_that_cannot_be_signalled_is_unknown_and_the_run_goes_on(live):  # noqa: F811
    effects = {}

    async def go():
        turn_id = await _start(live, "otto", "c3")
        turn, release, work = _job(live, "otto", effects)
        live._active_sessions.clear()  # the gateway holds no guard for it: nothing to signal
        answer = await _stop(live, "otto", turn_id)
        release.set()
        await work
        await _wait(lambda: turn.ended, "the run did not end")
        _one_run_only(live, turn)
        return answer, turn

    answer, turn = run(go())
    assert answer[0] == 503 and answer[1]["error"]["code"] == "stop_unavailable"
    assert not turn.interrupted
    assert effects == {"otto": 1}, "the run went on: its effect happened, as the call says it may"


@pytest.mark.parametrize("outcome", ["success", "cancelled"])
def test_an_in_flight_effect_can_commit_after_stopping(live, outcome):  # noqa: F811
    effects, events = [], []
    live.hub.add_listener(lambda e: events.append(e) if e["type"].startswith(("tool.", "turn.")) else None)

    async def go():
        commit, finish = asyncio.Event(), asyncio.Event()
        live.final_reply = finish.wait  # hold the runner open after it sees the signal
        turn_id = await _start(live, "otto", "c4")
        turn = live.turns_by_bot["otto"]

        async def tool():
            live.set_status_text("otto", "sending a synthetic email")
            await commit.wait()  # already in flight, independent of the runner's interrupt flag
            effects.append("email")
            live.set_status_text("otto", None)

        def timeline():
            return [e["type"] for e in events]

        work = asyncio.create_task(tool())
        await _wait(lambda: "tool.started" in timeline(), "tool did not start")
        answer = await _stop(live, "otto", turn_id)
        assert answer == (200, {"turn_id": turn_id, "result": "stopping"})
        await _wait(lambda: turn.interrupted, "runner missed the signal")
        assert timeline() == ["turn.started", "tool.started"] and not effects
        commit.set()
        await work
        assert effects == ["email"] and "turn.completed" not in timeline()
        if outcome == "cancelled":
            # A separate gateway cancellation, never a promise made by the soft stop.
            await live.cancel_session_processing(turn.key, discard_pending=False)
        else:
            finish.set()
        await _wait(lambda: "turn.completed" in timeline(), "no terminal event")
        assert timeline() == ["turn.started", "tool.started", "tool.completed", "turn.completed"]
        assert all(e["data"]["turn_id"] == turn_id for e in events)
        assert events[1]["data"]["tool_id"] == events[2]["data"]["tool_id"]
        assert events[-1]["data"]["outcome"] == outcome
        _one_run_only(live, turn)

    run(go())
    assert effects == ["email"]
