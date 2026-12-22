"""The judge chain and its endpoint (T-215): "was this line meant for a bot, and which one?".

No Hermes Agent and no real provider: the chain runs over fake providers, the endpoint over a
scripted bridge, and the two provider types over a local fake server and a fake ``jev`` command.
Nothing here can reach Google or OpenRouter, so nothing here can bill.
"""

from __future__ import annotations

import asyncio
import fcntl
import json
import logging
import sys
import time

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract, judge
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import create_app

from .conftest import FIXED_EPOCH, check_fixture, fixed_clock, run

BOTS = [
    contract.bot("otto", "Otto", is_default=True),
    contract.bot("rose", "Rose"),
    contract.bot("cook", "Cook"),
]

# A line no log may ever carry.
SECRET_LINE = "Rose, remind me that the locker code is 7 3 9 1 zebra"


class FakeProvider:
    """A provider that answers [answers], or fails with [fails], and records every question."""

    def __init__(self, name: str, answers: dict | None = None, fails: str | None = None, delay: float = 0.0):
        self.name = name
        self.answers = answers
        self.fails = fails
        self.delay = delay
        self.calls: list[tuple[str, dict]] = []

    async def decide(self, evidence: str, questions: dict, timeout: float) -> dict:
        self.calls.append((evidence, questions))
        if self.delay:
            await asyncio.sleep(self.delay)
        if self.fails:
            raise judge.ProviderFailed(self.fails)
        return self.answers


def says(bot: str, confidence: float = 0.9, to_a_bot: float = 0.95) -> dict:
    """A provider's answers, in the shared (Jev and Gemini Decisions) answer shape."""
    others = 1.0 - confidence
    return {
        "addressed_to_bot": {"type": "noul", "noul": to_a_bot},
        "which_bot": {"type": "choice", "choice": bot, "confidence": confidence,
                      "probabilities": {bot: confidence, "otto" if bot != "otto" else "rose": others}},
    }


def ask(chain: judge.JudgeChain, transcript: str = "Rose, what's for dinner", current: str = "otto"):
    return run(chain.addressed(transcript, current, BOTS))


# The chain ------------------------------------------------------------------------------------


def test_a_failing_first_provider_hands_over_to_the_next():
    first = FakeProvider("gemini-paid", fails="HTTP_402")
    second = FakeProvider("jev", answers=says("rose"))
    third = FakeProvider("gemini-free", answers=says("otto"))

    verdict = ask(judge.JudgeChain([first, second, third]))

    assert verdict.bot == "rose"
    assert verdict.provider == "jev"
    assert verdict.attempts == [{"provider": "gemini-paid", "error": "HTTP_402"}]
    assert len(first.calls) == 1 and len(second.calls) == 1
    assert third.calls == [], "a provider after one that answered is never asked"


def test_a_low_confidence_answer_is_returned_as_it_is_not_retried_elsewhere():
    unsure = FakeProvider("gemini-paid", answers=says("rose", confidence=0.34))
    next_one = FakeProvider("jev", answers=says("nobody", confidence=0.99))

    verdict = ask(judge.JudgeChain([unsure, next_one]))

    assert (verdict.bot, verdict.confidence, verdict.provider) == ("rose", 0.34, "gemini-paid")
    assert next_one.calls == [], "doubt is not a failure: the chain moves on only when a provider fails"
    assert verdict.attempts == []


def test_an_exact_addressing_tie_is_not_permission_even_for_a_confident_name():
    for name in ("nobody", "rose"):
        provider = FakeProvider("scripted", answers=says(name, confidence=1.0, to_a_bot=0.5))
        spare = FakeProvider("unused", answers=says("otto"))
        verdict = ask(judge.JudgeChain([provider, spare]), transcript="check the blue parcel")
        assert verdict.addressed_to_bot is False
        assert verdict.confidence == 1.0
        assert len(provider.calls) == 1 and not spare.calls


def test_an_answer_naming_no_bot_means_the_call_stays_where_it_is():
    verdict = ask(judge.JudgeChain([FakeProvider("jev", answers=says("nobody"))]), "tell Rose's sister I'm late")
    assert verdict.bot is None
    assert verdict.addressed_to_bot is True


def test_a_provider_too_slow_to_answer_counts_as_failed():
    slow = FakeProvider("gemini-paid", answers=says("cook"), delay=5)
    quick = FakeProvider("jev", answers=says("rose"))

    verdict = ask(judge.JudgeChain([slow, quick], timeout=0.05))

    assert verdict.provider == "jev"
    assert verdict.attempts == [{"provider": "gemini-paid", "error": "TIMEOUT"}]


def test_an_answer_the_chain_cannot_read_counts_as_failed():
    # A bot the question never offered, a missing answer, a probability out of range: all failures.
    wrong_bot = FakeProvider("gemini-paid", answers=says("klaw"))
    no_answers = FakeProvider("jev", answers={})
    bad_noul = FakeProvider("gemini-free", answers={**says("rose"), "addressed_to_bot": {"type": "noul", "noul": 7}})
    good = FakeProvider("last", answers=says("rose"))

    verdict = ask(judge.JudgeChain([wrong_bot, no_answers, bad_noul, good]))

    assert verdict.provider == "last"
    assert [a["error"] for a in verdict.attempts] == ["MALFORMED", "MALFORMED", "MALFORMED"]


def test_a_provider_that_crashes_counts_as_failed():
    class Broken:
        name = "broken"

        async def decide(self, evidence, questions, timeout):
            raise RuntimeError(f"boom while reading {evidence}")

    verdict = ask(judge.JudgeChain([Broken(), FakeProvider("jev", answers=says("rose"))]))
    assert verdict.attempts == [{"provider": "broken", "error": "ERROR"}]


def test_when_every_provider_fails_there_is_no_judge():
    chain = judge.JudgeChain([FakeProvider("gemini-paid", fails="HTTP_402"), FakeProvider("jev", fails="UNREACHABLE")])
    try:
        ask(chain)
    except judge.NoJudge as no:
        assert no.reason == "failed"
        assert no.attempts == [{"provider": "gemini-paid", "error": "HTTP_402"}, {"provider": "jev", "error": "UNREACHABLE"}]
    else:
        raise AssertionError("a chain whose every provider failed must say there is no judge")


def test_the_whole_chain_answers_inside_its_budget_so_the_phone_still_hears_it():
    # Haiku 7: three slow providers must not add up past the phone's wait. The chain's budget caps
    # the whole walk, and a provider with no time left is not asked.
    slow = [FakeProvider(name, answers=says("rose"), delay=5.0) for name in ("gemini-paid", "jev", "gemini-free")]
    chain = judge.JudgeChain(slow, timeout=0.5, budget=0.85)

    started = time.monotonic()
    try:
        ask(chain)
    except judge.NoJudge as no:
        attempts = no.attempts
    elapsed = time.monotonic() - started

    assert elapsed < 1.1, elapsed
    assert attempts == [{"provider": "gemini-paid", "error": "TIMEOUT"}, {"provider": "jev", "error": "TIMEOUT"},
                        {"provider": "gemini-free", "error": "NO_TIME"}]
    assert slow[2].calls == []


def test_a_provider_with_only_a_sliver_left_is_skipped():
    first = FakeProvider("first", fails="UNREACHABLE", delay=0.1)
    unused = FakeProvider("unused", answers=says("rose"))
    chain = judge.JudgeChain([first, unused], budget=0.3)

    with pytest.raises(judge.NoJudge) as stopped:
        ask(chain)

    assert stopped.value.reason == "failed"
    assert stopped.value.attempts == [{"provider": "first", "error": "UNREACHABLE"},
                                      {"provider": "unused", "error": "NO_TIME"}]
    assert unused.calls == []


def test_the_chains_budget_is_under_the_phones_wait_for_it():
    # The phone waits 3 s for the plugin (HermesBackend.JUDGE_TIMEOUT_MS) and its engine 4 s
    # (CallEngine.JUDGE_TIMEOUT_MS); the chain must give up before the phone does.
    assert judge.DEFAULT_BUDGET < judge.PHONE_WAITS
    assert judge.JudgeChain([]).budget == judge.DEFAULT_BUDGET


def test_the_chain_off_is_no_judge_and_asks_no_provider():
    chain = judge.JudgeChain([])
    assert not chain.on
    try:
        ask(chain)
    except judge.NoJudge as no:
        assert no.reason == "off"
    else:
        raise AssertionError("a chain that is off must say there is no judge")


def test_the_question_offers_every_bot_and_a_choice_for_naming_none():
    provider = FakeProvider("jev", answers=says("rose"))
    ask(judge.JudgeChain([provider]), "Rose, what's for dinner", current="otto")

    evidence, questions = provider.calls[0]
    assert "Rose, what's for dinner" in evidence
    assert set(questions) == {"addressed_to_bot", "which_bot"}
    assert questions["addressed_to_bot"]["type"] == "noul"
    assert questions["which_bot"]["type"] == "choice"
    assert set(questions["which_bot"]["criteria"]) == {"otto", "rose", "cook", judge.NO_BOT}
    assert "Otto" in evidence, "the provider is told whom the call is with"


# Configuration --------------------------------------------------------------------------------


def test_out_of_the_box_the_chain_is_off():
    chain, problems = judge.from_config(None)
    assert not chain.on
    assert problems == []


def test_one_config_line_turns_on_the_billed_chain():
    chain, problems = judge.from_config(["gemini-paid", "jev"])
    assert problems == []
    assert chain.names == ["gemini-paid", "jev"]


def test_the_free_key_is_refused_unless_training_on_burooj_s_words_is_allowed():
    # The free Gemini key trains on what it is sent: listed last, it would get real transcripts
    # whenever the billed providers fail. It joins the chain only with an explicit yes.
    chain, problems = judge.from_config(list(judge.TICKET_ORDER))
    assert chain.names == ["gemini-paid", "openai", "jev"]
    assert len(problems) == 1 and "judge_allow_training_provider" in problems[0]


def test_with_an_explicit_yes_the_chain_runs_in_the_tickets_order():
    chain, problems = judge.from_config(list(judge.TICKET_ORDER), allow_training=True)
    assert problems == []
    assert chain.names == ["gemini-paid", "openai", "jev", "gemini-free"]


def test_a_provider_the_plugin_does_not_know_is_reported_and_skipped():
    chain, problems = judge.from_config(["jev", "gpt-9", "jev"])
    assert chain.names == ["jev"]
    assert len(problems) == 2


def test_a_chain_that_is_not_a_list_is_reported_and_off():
    chain, problems = judge.from_config("gemini-paid")
    assert not chain.on
    assert len(problems) == 1


# The endpoint ---------------------------------------------------------------------------------


class Bridge:
    async def list_bots(self):
        return BOTS

    async def send_text(self, *args, **kwargs):
        raise AssertionError("the judge sends nothing to a bot")


def call_judge(tmp_path, chain, body, *, key: str | None = "valid", bridge=None) -> tuple[int, dict]:
    keys = DeviceKeyStore(tmp_path / "devices.json")
    issued = keys.issue("radio-test")
    app = create_app(bridge if bridge is not None else Bridge(), keys,
                     EventHub(clock=fixed_clock, epoch=FIXED_EPOCH), judge=chain)

    async def go():
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            headers = {"Authorization": f"Bearer {issued if key == 'valid' else key}"} if key else {}
            resp = await client.post(f"{contract.BASE_PATH}/judge/addressed", json=body, headers=headers)
            return resp.status, await resp.json()
        finally:
            await client.close()

    return run(go())


def test_the_endpoint_answers_which_bot_was_addressed(tmp_path):
    chain = judge.JudgeChain([FakeProvider("gemini-paid", fails="HTTP_402"), FakeProvider("jev", answers=says("rose", 0.81))])

    status, body = call_judge(tmp_path, chain, {"transcript": "Rose, what's for dinner", "current_bot": "otto"})

    assert status == 200
    assert body["bot"] == "rose" and body["addressed_to_bot"] is True
    assert body["provider"] == "jev" and body["confidence"] == 0.81
    assert body["attempts"] == [{"provider": "gemini-paid", "error": "HTTP_402"}]
    check_fixture("judge-addressed.json", {**body, "ms": 0})


def test_the_endpoint_with_the_chain_off_says_no_judge(tmp_path):
    status, body = call_judge(tmp_path, judge.JudgeChain([]), {"transcript": "Rose, what's for dinner", "current_bot": "otto"})
    assert status == 503
    assert body["error"]["code"] == "no_judge"
    check_fixture("no-judge.json", body)


def test_the_endpoint_without_a_chain_at_all_says_no_judge(tmp_path):
    status, body = call_judge(tmp_path, None, {"transcript": "Rose, what's for dinner", "current_bot": "otto"})
    assert (status, body["error"]["code"]) == (503, "no_judge")


def test_the_endpoint_when_every_provider_fails_says_judge_failed(tmp_path):
    # T-312: a chain that is on but failed this time is not one that is off. The phone holds a line that calls no bot
    # by name when the judge failed, and asks again next line; with the chain off it stops asking.
    chain = judge.JudgeChain([FakeProvider("jev", fails="UNREACHABLE")])
    status, body = call_judge(tmp_path, chain, {"transcript": "Rose, what's for dinner", "current_bot": "otto"})
    assert (status, body["error"]["code"]) == (503, "judge_failed")
    check_fixture("judge-failed.json", body)


def test_the_bot_list_and_slow_providers_share_the_response_budget(tmp_path):
    class SlowBridge(Bridge):
        async def list_bots(self):
            await asyncio.sleep(1)
            return BOTS

    first = FakeProvider("first", delay=5)
    second = FakeProvider("second", delay=5)
    chain = judge.JudgeChain([first, second], timeout=1.4)

    started = time.monotonic()
    status, body = call_judge(tmp_path, chain, {"transcript": SECRET_LINE, "current_bot": "otto"}, bridge=SlowBridge())
    elapsed = time.monotonic() - started

    assert (status, body["error"]["code"]) == (503, "judge_failed")
    assert elapsed < 2.9, elapsed
    assert len(first.calls) == 1
    assert second.calls == []


def test_bot_list_timeout_is_transient_and_asks_no_provider(tmp_path, caplog):
    class StalledBridge(Bridge):
        async def list_bots(self):
            await asyncio.sleep(0.5)
            return BOTS

    unused = FakeProvider("unused", answers=says("rose"))
    chain = judge.JudgeChain([unused], budget=0.1)

    status, body = call_judge(tmp_path, chain, {"transcript": SECRET_LINE, "current_bot": "otto"}, bridge=StalledBridge())

    assert (status, body["error"]["code"]) == (503, "judge_failed")
    assert unused.calls == []
    assert SECRET_LINE not in json.dumps(body) + caplog.text


def test_with_the_chain_off_the_endpoint_does_not_ask_hermes_for_its_bots(tmp_path):
    # Haiku 4: an off chain answers no_judge before any work.
    class CountingBridge(Bridge):
        asked = 0

        async def list_bots(self):
            CountingBridge.asked += 1
            return BOTS

    keys = DeviceKeyStore(tmp_path / "devices.json")
    issued = keys.issue("radio-test")
    app = create_app(CountingBridge(), keys, EventHub(clock=fixed_clock, epoch=FIXED_EPOCH), judge=judge.JudgeChain([]))

    async def go():
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            resp = await client.post(f"{contract.BASE_PATH}/judge/addressed", headers={"Authorization": f"Bearer {issued}"},
                                     json={"transcript": "Rose, what's for dinner", "current_bot": "otto"})
            return resp.status
        finally:
            await client.close()

    assert run(go()) == 503
    assert CountingBridge.asked == 0


def test_the_judge_needs_the_device_key(tmp_path):
    provider = FakeProvider("jev", answers=says("rose"))
    for key in (None, "cpr_not_a_key"):
        status, body = call_judge(tmp_path, judge.JudgeChain([provider]), {"transcript": "Rose, hi", "current_bot": "otto"}, key=key)
        assert (status, body["error"]["code"]) == (401, "unauthorized")
    assert provider.calls == [], "nothing reaches a provider without a valid key"


def test_the_endpoint_refuses_a_bad_question(tmp_path):
    chain = judge.JudgeChain([FakeProvider("jev", answers=says("rose"))])
    cases = {
        "no transcript": ({"current_bot": "otto"}, 400, "bad_request"),
        "blank transcript": ({"transcript": "  ", "current_bot": "otto"}, 400, "bad_request"),
        "no current bot": ({"transcript": "Rose, hi"}, 400, "bad_request"),
        "too long": ({"transcript": "x" * (judge.MAX_TRANSCRIPT + 1), "current_bot": "otto"}, 413, "too_long"),
        "unknown bot": ({"transcript": "Rose, hi", "current_bot": "nobody-here"}, 404, "unknown_bot"),
        "not an object": (["Rose, hi"], 400, "bad_request"),
    }
    for name, (body, want_status, want_code) in cases.items():
        status, answer = call_judge(tmp_path, chain, body)
        assert (status, answer["error"]["code"]) == (want_status, want_code), name


def test_the_judge_never_logs_the_transcript(tmp_path, caplog):
    chain = judge.JudgeChain([
        FakeProvider("gemini-paid", fails="HTTP_402"),
        FakeProvider("broken", answers={"which_bot": SECRET_LINE}),
        FakeProvider("jev", answers=says("rose")),
    ])
    with caplog.at_level(logging.DEBUG):
        call_judge(tmp_path, chain, {"transcript": SECRET_LINE, "current_bot": "otto"})
        call_judge(tmp_path, judge.JudgeChain([]), {"transcript": SECRET_LINE, "current_bot": "otto"})
    logged = "\n".join(r.getMessage() + " " + str(r.exc_info or "") for r in caplog.records)
    assert "judge" in logged, "the judge does log what happened"
    for word in ("locker", "zebra", "7 3 9 1"):
        assert word not in logged


# The providers --------------------------------------------------------------------------------


def fake_gemini(status: int, reply: dict, seen: list):
    async def decisions(request: web.Request) -> web.Response:
        seen.append((request.headers.get("x-goog-api-key"), await request.json()))
        return web.json_response(reply, status=status)

    app = web.Application()
    app.router.add_post("/v1beta/decisions", decisions)
    return app


def run_gemini(status: int, reply: dict, environ: dict, seen: list) -> dict:
    async def go():
        server = TestServer(fake_gemini(status, reply, seen))
        await server.start_server()
        try:
            provider = judge.GeminiDecisions("gemini-free", "DECIDE_GEMINI_API_KEY",
                                             base_url=str(server.make_url("/v1beta")), environ=environ)
            return await provider.decide("evidence", {"q": {"type": "noul", "instructions": "?"}}, timeout=2)
        finally:
            await server.close()

    return run(go())


def test_gemini_decisions_sends_the_key_in_a_header_and_the_questions_in_one_request():
    seen: list = []
    answers = run_gemini(200, {"answers": says("rose")}, {"DECIDE_GEMINI_API_KEY": "k-test"}, seen)

    assert answers == says("rose")
    key, body = seen[0]
    assert key == "k-test"
    assert body == {"model": "gemini-decision-2", "input": "evidence", "questions": {"q": {"type": "noul", "instructions": "?"}}}


def test_gemini_decisions_without_credit_fails_with_its_status():
    try:
        run_gemini(402, {"error": {"code": "billing", "message": "no credit"}}, {"DECIDE_GEMINI_API_KEY": "k"}, [])
    except judge.ProviderFailed as failed:
        assert failed.code == "HTTP_402"
    else:
        raise AssertionError("HTTP 402 must fail the provider so the chain moves on")


def run_openai(status: int, reply: dict, environ: dict, seen: list) -> tuple:
    """The addressing questions through the OpenAI provider and the chain's own reader."""
    async def decisions(request: web.Request) -> web.Response:
        seen.append((request.headers.get("Authorization"), await request.json()))
        return web.json_response(reply, status=status)

    async def go():
        app = web.Application()
        app.router.add_post("/v1/decisions", decisions)
        server = TestServer(app)
        await server.start_server()
        try:
            provider = judge.OpenAIDecisions(base_url=str(server.make_url("/v1")), environ=environ)
            questions = judge.addressing_questions("Otto", BOTS)
            answers = await provider.decide("evidence", questions, timeout=2)
            return judge.read_answers(answers, list(questions["which_bot"]["criteria"]))
        finally:
            await server.close()

    return run(go())


OPENAI_KEY = {"COCKPIT_JUDGE_OPENAI_KEY": "k-test"}


def openai_says(bot: str, meant: float = 0.9) -> dict:
    return {"answers": [
        {"type": "choice", "name": "which_bot", "choice": bot, "confidence": 0.8,
         "probabilities": [{"value": bot, "probability": 0.9}]},
        {"type": "predicate", "name": "addressed_to_bot", "probability": meant},
    ]}


def test_openai_decisions_asks_both_questions_in_its_own_shape_and_reads_them_back_by_name():
    seen: list = []
    assert run_openai(200, openai_says("rose"), OPENAI_KEY, seen) == (True, "rose", 0.8)

    [(key, body)] = seen
    assert key == "Bearer k-test"
    assert (body["model"], body["input"]) == ("gpt-6-luna", "evidence")
    meant, which = body["questions"]
    assert (meant["type"], meant["name"]) == ("predicate", "addressed_to_bot")
    assert (which["type"], which["name"]) == ("choice", "which_bot")
    assert [c["value"] for c in which["choices"]] == [*(b["id"] for b in BOTS), judge.NO_BOT]
    assert all(c["description"] for c in which["choices"])


def test_openai_decisions_can_say_no_bot_was_named_and_the_line_was_for_the_room():
    assert run_openai(200, openai_says(judge.NO_BOT, meant=0.1), OPENAI_KEY, []) == (False, None, 0.8)


def test_an_openai_answer_that_cannot_be_used_fails_the_provider():
    refused = {"answers": [{"type": "refusal", "name": "which_bot"}, openai_says("rose")["answers"][1]]}
    for status, reply, environ, code in (
        (200, refused, OPENAI_KEY, "MALFORMED"),
        (200, {"answers": openai_says("rose")["answers"][:1]}, OPENAI_KEY, "MALFORMED"),
        (200, {"answers": {"which_bot": "rose"}}, OPENAI_KEY, "MALFORMED"),
        (200, openai_says("a stranger"), OPENAI_KEY, "MALFORMED"),
        (429, {"error": {"message": "no credit"}}, OPENAI_KEY, "HTTP_429"),
    ):
        try:
            run_openai(status, reply, environ, [])
        except judge.ProviderFailed as failed:
            assert failed.code == code
        else:
            raise AssertionError(f"{reply} must fail the provider so the chain moves on")


def test_openai_decisions_never_borrows_another_tools_key():
    seen: list = []
    try:
        run_openai(200, openai_says("rose"), {"OPENAI_API_KEY": "other", "COCKPIT_LIVE_OPENAI_KEY": "live"}, seen)
    except judge.ProviderFailed as failed:
        assert failed.code == "NO_CREDENTIAL"
    else:
        raise AssertionError("a missing key must fail the provider")
    assert seen == []


def test_gemini_decisions_without_its_key_fails_before_any_request():
    seen: list = []
    try:
        run_gemini(200, {"answers": says("rose")}, {}, seen)
    except judge.ProviderFailed as failed:
        assert failed.code == "NO_CREDENTIAL"
    else:
        raise AssertionError("a missing key must fail the provider")
    assert seen == []


def test_jev_runs_the_jev_command_with_the_questions_and_reads_its_answers(tmp_path):
    record = tmp_path / "seen.json"
    script = tmp_path / "fake_jev.py"
    script.write_text(
        "import json, sys\n"
        "args = sys.argv[1:]\n"
        "questions = json.load(open(args[args.index('--questions-file') + 1]))\n"
        f"json.dump({{'args': args, 'stdin': sys.stdin.read(), 'questions': questions}}, open({str(record)!r}, 'w'))\n"
        f"print(json.dumps({{'ok': True, 'data': {{'answers': {says('cook')!r}}}}}))\n"
    )
    provider = judge.JevCli(command=[sys.executable, str(script)])

    answers = run(provider.decide("the evidence", {"q": {"type": "noul", "instructions": "?"}}, timeout=10))

    assert answers == says("cook")
    seen = json.loads(record.read_text())
    assert seen["stdin"] == "the evidence"
    assert seen["questions"] == {"q": {"type": "noul", "instructions": "?"}}
    assert seen["args"][:2] == ["ask", "-"] and "--model" in seen["args"]


def test_jev_that_reports_a_failure_or_is_missing_fails_the_provider(tmp_path):
    script = tmp_path / "failing_jev.py"
    script.write_text("import json\nprint(json.dumps({'ok': False, 'error': {'code': 'RATE_LIMITED', 'message': 'slow down'}}))\n")
    for command, code in (([sys.executable, str(script)], "RATE_LIMITED"), ([str(tmp_path / "no-such-jev")], "UNAVAILABLE")):
        try:
            run(judge.JevCli(command=command).decide("e", {"q": {"type": "noul", "instructions": "?"}}, timeout=10))
        except judge.ProviderFailed as failed:
            assert failed.code == code
        else:
            raise AssertionError(f"{command} must fail the provider")


def _alive(pid: int) -> bool:
    import os
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    return True


def test_a_jev_too_slow_for_the_chain_is_killed_not_left_running(tmp_path):
    # The chain's own time limit cancels the provider; the jev process must die with it, or every
    # slow answer leaves one running (and billing).
    pid_file = tmp_path / "pid"
    script = tmp_path / "slow_jev.py"
    script.write_text(f"import os, time\nopen({str(pid_file)!r}, 'w').write(str(os.getpid()))\ntime.sleep(30)\n")
    chain = judge.JudgeChain([judge.JevCli(command=[sys.executable, str(script)]), FakeProvider("gemini-free", answers=says("rose"))],
                             timeout=1.0)

    verdict = ask(chain)

    assert verdict.attempts == [{"provider": "jev", "error": "TIMEOUT"}]
    pid = int(pid_file.read_text())
    assert not _alive(pid), f"jev (pid {pid}) is still running after the chain gave up on it"


def test_a_jev_whose_request_is_cancelled_is_killed(tmp_path):
    # The phone hangs up mid-question: the handler is cancelled, and jev must not outlive it.
    pid_file = tmp_path / "pid"
    script = tmp_path / "slow_jev.py"
    script.write_text(f"import os, time\nopen({str(pid_file)!r}, 'w').write(str(os.getpid()))\ntime.sleep(30)\n")
    provider = judge.JevCli(command=[sys.executable, str(script)])

    async def go():
        task = asyncio.create_task(provider.decide("e", {"q": {"type": "noul", "instructions": "?"}}, timeout=20))
        for _ in range(100):
            await asyncio.sleep(0.05)
            if pid_file.exists() and pid_file.read_text():
                break
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass

    run(go())
    pid = int(pid_file.read_text())
    assert not _alive(pid), f"jev (pid {pid}) is still running after its request was cancelled"


@pytest.mark.parametrize("outcome", ["timeout", "cancel"])
def test_jev_cleans_up_its_child_after_the_launcher_exits(tmp_path, outcome):
    # A live child holds a temporary lock and inherits the launcher's stdout. A dead child
    # releases the lock even if the OS has not yet reaped it. Both test processes self-expire.
    worker = """\
import fcntl, pathlib, sys, time

lock, stop = map(pathlib.Path, sys.argv[1:])
with lock.open('a') as handle:
    fcntl.flock(handle, fcntl.LOCK_EX)
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline and not stop.exists():
        time.sleep(0.02)
"""
    child_lock = tmp_path / "child.lock"
    other_lock = tmp_path / "other.lock"
    stop = tmp_path / "stop"
    launcher = (
        "import subprocess, sys\n"
        f"subprocess.Popen([sys.executable, '-c', {worker!r}, {str(child_lock)!r}, {str(stop)!r}])\n"
    )

    def locked(path):
        with path.open("a") as handle:
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return True
        return False

    async def wait_for_lock(path, held):
        for _ in range(50):
            if locked(path) == held:
                return True
            await asyncio.sleep(0.02)
        return False

    async def go():
        other = await asyncio.create_subprocess_exec(
            sys.executable, "-c", worker, str(other_lock), str(stop), start_new_session=True)
        try:
            assert await wait_for_lock(other_lock, True)
            provider = judge.JevCli(command=[sys.executable, "-c", launcher])
            task = asyncio.create_task(provider.decide("synthetic", {}, timeout=1.5))
            assert await wait_for_lock(child_lock, True)

            if outcome == "cancel":
                task.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await task
            else:
                with pytest.raises(judge.ProviderFailed, match="^TIMEOUT$"):
                    await task

            assert await wait_for_lock(child_lock, False), "the launcher's child still holds its lock"
            assert locked(other_lock), "an unrelated process group was interrupted"
        finally:
            stop.touch()
            await other.wait()
            await wait_for_lock(child_lock, False)

    run(go())
