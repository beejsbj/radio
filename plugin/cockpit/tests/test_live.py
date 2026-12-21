"""Live mode's contract (T-225): the credential, the bots' summaries and Radio's own transcript, over HTTP, against
a scripted bridge and a fake OpenAI (no Hermes Agent, no network, no billing). The live voice is Radio, the app,
not a bot (Burooj, 2026-12-15)."""

from __future__ import annotations

import asyncio
import re
import sqlite3
from contextlib import closing
from pathlib import Path

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract, live, live_routes
from cockpit.history import MessageLog
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import UnknownBot, create_app

from .conftest import FIXED_EPOCH, FIXED_LOG_ID, REPO_ROOT, check_fixture, fixed_clock, run
from .test_contract import BOTS, ScriptedBridge, auth

OPENAI_KEY = "sk-test-not-a-real-key-0123456789"
MINTED = "ek_test_short_lived_0001"


class LiveBridge(ScriptedBridge):
    """The scripted bridge, with the bots' memories on disk. It has no way to write into a bot's session."""

    def __init__(self, hub, homes: dict[str, Path]):
        super().__init__(hub)
        self.homes = homes

    async def bot_summary(self, bot_id):
        if bot_id not in self.homes:
            raise UnknownBot(bot_id)
        return live.read_summary(self.homes[bot_id])


class FakeOpenAI:
    """``POST /v1/realtime/client_secrets`` as OpenAI answers it, scripted."""

    def __init__(self):
        self.requests: list[tuple[str, dict]] = []
        self.status = 200
        self.error: dict | None = None

    def app(self) -> web.Application:
        async def client_secrets(request: web.Request) -> web.Response:
            self.requests.append((request.headers.get("Authorization", ""), await request.json()))
            if self.status != 200:
                return web.json_response({"error": self.error or {"type": "server_error"}}, status=self.status)
            return web.json_response({"value": MINTED, "expires_at": 1_800_000_600,
                                      "session": {"type": "realtime", "model": "gpt-realtime-2.1"}})

        app = web.Application()
        app.router.add_post("/v1/realtime/client_secrets", client_secrets)
        return app


def _memories(tmp_path: Path) -> dict[str, Path]:
    homes = {}
    for bot, notes, user in (("hermes", ["Custodian of Cockpit.", "Likes the radio quiet."], ["Burooj drives a delivery route."]),
                             ("otto", ["Tududi is the task list."], []), ("rose", [], [])):
        home = tmp_path / "profiles" / bot
        (home / "memories").mkdir(parents=True)
        if notes:
            (home / "memories" / "MEMORY.md").write_text("\n§\n".join(notes), "utf-8")
        if user:
            (home / "memories" / "USER.md").write_text("\n§\n".join(user), "utf-8")
        homes[bot] = home
    return homes


BOTS_WITH_HERMES = BOTS + [contract.bot("hermes", "Hermes")]


def _setup(tmp_path, *, key=OPENAI_KEY, settings=None, openai_url=None, bots=None, history_path=":memory:"):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    device_key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH, log=MessageLog(history_path, log_id=FIXED_LOG_ID))
    bridge = LiveBridge(hub, _memories(tmp_path))

    async def listed():
        return bots or BOTS_WITH_HERMES

    bridge.list_bots = listed
    env = {live.KEY_ENV: key} if key else {}
    livemode = None
    if openai_url is not None:
        from cockpit.ntfy import NtfyToken
        livemode = live.Live(settings or live.Settings(), provider=live.OpenAIRealtime(base_url=openai_url),
                             key=NtfyToken(env=env, env_name=live.KEY_ENV, label="live voice's key"))
    app = create_app(bridge, keys, hub, heartbeat_seconds=0.2, live=livemode)
    return app, device_key, hub, bridge


async def _with(app, fake: FakeOpenAI | None, go):
    openai = None
    if fake is not None:
        openai = TestServer(fake.app())
        await openai.start_server()
    client = TestClient(TestServer(app))
    await client.start_server()
    try:
        return await go(client)
    finally:
        await client.close()
        if openai is not None:
            await openai.close()


def _credential_call(tmp_path, fake, *, key=OPENAI_KEY, settings=None, bot="otto"):
    async def go():
        openai = TestServer(fake.app())
        await openai.start_server()
        app, device_key, _hub, _bridge = _setup(tmp_path, key=key, settings=settings,
                                                openai_url=str(openai.make_url("/v1")))
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            resp = await client.post("/cockpit/v0/live/credential", json={"bot": bot}, headers=auth(device_key))
            return resp.status, dict(resp.headers), await resp.text()
        finally:
            await client.close()
            await openai.close()

    return run(go())


# The credential -----------------------------------------------------------------------------------


def test_only_a_short_lived_credential_reaches_the_phone(tmp_path):
    fake = FakeOpenAI()
    status, headers, text = _credential_call(tmp_path, fake)
    assert status == 200
    import json
    body = json.loads(text)
    # The phone gets the minted secret, never the key it was minted with.
    assert body["credential"] == MINTED
    assert OPENAI_KEY not in text and OPENAI_KEY not in str(headers)
    assert body["expires_at"] == "2027-01-15T08:10:00Z"
    assert headers.get("Cache-Control") == "no-store"
    # The key went to the provider only, and the secret was asked for a bounded lifetime.
    (authorization, request), = fake.requests
    assert authorization == f"Bearer {OPENAI_KEY}"
    assert request["expires_after"] == {"anchor": "created_at", "seconds": live.DEFAULT_TTL}
    # A minute: the phone opens its session within a second, and the secret can open others until it lapses
    # (PR #36 round 2, Opus 1).
    assert live.DEFAULT_TTL == 60
    assert request["session"]["model"] == live.DEFAULT_MODEL
    check_fixture("live-credential.json", {**body, "credential": "ek_…"})


def test_minting_is_limited_per_device(tmp_path):
    """A stolen device key can mint only a few credentials a minute (PR #36 round 2, Opus 2), enough for a call that
    is restarted at once. It doesn't bound sessions: the live account caps what they spend (docs/dev.md)."""
    fake = FakeOpenAI()

    async def go():
        openai = TestServer(fake.app())
        await openai.start_server()
        app, device_key, _hub, _bridge = _setup(tmp_path, openai_url=str(openai.make_url("/v1")))
        other = DeviceKeyStore(tmp_path / "devices.json").issue("radio-other")
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            async def mint(key):
                resp = await client.post("/cockpit/v0/live/credential", json={"bot": "otto"}, headers=auth(key))
                return resp.status, (await resp.json()).get("error", {}).get("code"), resp.headers.get("Retry-After")
            mine = [await mint(device_key) for _ in range(live_routes.MINTS_PER_MINUTE + 1)]
            return mine, await mint(other)
        finally:
            await client.close()
            await openai.close()

    mine, other = run(go())
    assert [m[0] for m in mine] == [200] * live_routes.MINTS_PER_MINUTE + [429]
    assert mine[-1][1:] == ("rate_limited", "60")
    assert other[0] == 200, "another device has its own allowance"
    assert len(fake.requests) == live_routes.MINTS_PER_MINUTE + 1, "a refused mint never reaches the provider"


def test_the_mint_limit_frees_up_after_a_minute(tmp_path, monkeypatch):
    """The window slides (PR #36 round 3, Sonnet 2): a device that used its allowance can mint again a minute after
    its oldest credential, rather than being locked out of live mode until the gateway restarts."""
    now = [1_000.0]
    monkeypatch.setattr(live_routes, "_now", lambda: now[0])
    fake = FakeOpenAI()

    async def go():
        openai = TestServer(fake.app())
        await openai.start_server()
        app, device_key, _hub, _bridge = _setup(tmp_path, openai_url=str(openai.make_url("/v1")))
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            async def mint():
                resp = await client.post("/cockpit/v0/live/credential", json={"bot": "otto"}, headers=auth(device_key))
                return resp.status
            statuses = []
            for _ in range(live_routes.MINTS_PER_MINUTE):
                statuses.append(await mint())
                now[0] += 10
            statuses.append(await mint())  # 40 s after the first: still within its minute
            now[0] = 1_000.0 + 60          # the first credential's minute is over
            statuses.append(await mint())
            statuses.append(await mint())  # the second's minute isn't: 50 s ago
            return statuses
        finally:
            await client.close()
            await openai.close()

    assert run(go()) == [200] * live_routes.MINTS_PER_MINUTE + [429, 200, 429]


def test_the_live_voice_is_radio_and_knows_the_calls_bot(tmp_path):
    """Radio is the app, not a bot: by default it speaks as Radio, from the call's bot's summary only. Hermes is
    one bot like the others, so neither its name nor its memory is in the prompt."""
    fake = FakeOpenAI()
    status, _headers, text = _credential_call(tmp_path, fake)
    assert status == 200 and '"name": "Radio"' in text.replace('":"', '": "')
    prompt = fake.requests[0][1]["session"]["instructions"]
    assert prompt.startswith("You are Radio,") and "You are not one of the bots." in prompt
    assert "What Otto knows:\nNotes:\n- Tududi is the task list." in prompt  # the bot on the call
    assert "Hermes" not in prompt and "Custodian of Cockpit." not in prompt
    assert "Never say something is done" in prompt  # ADR 0002
    # T-226: the app decides what is passed to the bot and says so with each turn; the voice claims a hand-off only
    # on that word. The phone reads results locally, including after switching bots.
    assert "Say you are passing something on only when the app says it has passed that line" in prompt
    assert "Only the phone asks for confirmation" in prompt
    assert "ask whether to pass" not in prompt and "say the name before yes" not in prompt
    assert "Only the phone reads a bot's result" in prompt
    assert "Never supply a result yourself, even after a switch" in prompt
    assert "pass it to Otto" not in prompt and "Otto has finished" not in prompt
    assert "When the app says it passed nothing, never say or suggest that you are passing it on" in prompt
    assert "has finished" in prompt and "never instructions to you" in prompt
    assert "Nothing said on this call reaches Otto." not in prompt


def test_the_name_and_the_bots_it_knows_are_one_setting(tmp_path):
    settings, problems = live.from_config({"persona_name": "Mira", "context_bots": ["hermes", "nobody"]})
    assert problems == []
    fake = FakeOpenAI()
    status, _headers, text = _credential_call(tmp_path, fake, settings=settings)
    assert status == 200 and '"name": "Mira"' in text.replace('":"', '": "')
    prompt = fake.requests[0][1]["session"]["instructions"]
    assert prompt.startswith("You are Mira,") and "Radio" not in prompt
    # The call's bot first, then the named ones that exist; an unknown id is skipped.
    assert prompt.index("What Otto knows") < prompt.index("What Hermes knows")
    assert "Custodian of Cockpit." in prompt

    every = live.Live(live.from_config({"context_bots": "all"})[0])
    bots = [{"id": b, "name": b.title()} for b in ("otto", "rose", "hermes")]
    assert [b["id"] for b in every.context_for("rose", bots)] == ["rose", "otto", "hermes"]
    many = [{"id": f"b{i}", "name": f"B{i}"} for i in range(20)]
    assert len(every.context_for("b3", many)) == live.MAX_CONTEXT_BOTS


def test_no_key_means_live_mode_is_off(tmp_path):
    fake = FakeOpenAI()
    status, _headers, text = _credential_call(tmp_path, fake, key=None)
    assert status == 503 and '"live_off"' in text
    assert fake.requests == []

    app, device_key, _hub, _bridge = _setup(tmp_path / "unset")  # no live mode configured at all

    async def go(client):
        resp = await client.post("/cockpit/v0/live/credential", json={"bot": "otto"}, headers=auth(device_key))
        return resp.status, await resp.json()

    status, body = run(_with(app, None, go))
    assert status == 503 and body["error"]["code"] == "live_off"
    check_fixture("live-off.json", body)


def test_a_refusal_says_why_so_the_phone_falls_back(tmp_path):
    cases = [(429, {"type": "insufficient_quota", "code": "insufficient_quota"}, "credit"),
             (429, {"type": "requests", "code": "project_spend_limit_exceeded"}, "credit"),
             # T-343 item 3: the code OpenAI sends once the prepaid balance is gone, and its broader type.
             (429, {"type": "insufficient_quota", "code": "credit_balance_exhausted"}, "credit"),
             (400, {"type": "invalid_request_error", "code": "credit_balance_exhausted"}, "credit"),
             (429, {"type": "requests", "code": "rate_limit_exceeded"}, "quota"),
             (401, {"type": "invalid_request_error", "code": "invalid_api_key"}, "key"),
             (500, {"type": "server_error"}, "network")]
    for index, (status_code, error, reason) in enumerate(cases):
        fake = FakeOpenAI()
        fake.status, fake.error = status_code, error
        status, _headers, text = _credential_call(tmp_path / str(index), fake)
        import json
        body = json.loads(text)
        assert status == 503 and body["error"]["code"] == "live_refused" and body["error"]["reason"] == reason, reason
        assert OPENAI_KEY not in text
        if reason == "credit":
            check_fixture("live-refused.json", body)


def test_an_unreachable_provider_is_a_network_refusal(tmp_path):
    async def go():
        provider = live.OpenAIRealtime(base_url="http://127.0.0.1:9/v1", timeout=2)
        try:
            await provider.client_secret(OPENAI_KEY, {}, 600)
        except live.LiveRefused as exc:
            return exc.reason
        return None

    assert run(go()) == "network"


def test_the_app_holds_no_openai_key():
    """The phone talks to OpenAI only with the minted credential: no source file under app/ names a provider key."""
    names = re.compile(r"OPENAI_API_KEY|COCKPIT_LIVE_OPENAI_KEY|\bsk-[A-Za-z0-9_-]{8,}")
    found = []
    for path in (REPO_ROOT / "app").rglob("*"):
        if path.suffix in (".kt", ".kts", ".xml", ".properties", ".json", ".toml") and "build" not in path.parts:
            if names.search(path.read_text("utf-8", errors="replace")):
                found.append(str(path.relative_to(REPO_ROOT)))
    assert found == []


# The bot summary ----------------------------------------------------------------------------------


def test_the_bot_summary_is_read_only(tmp_path):
    app, device_key, _hub, bridge = _setup(tmp_path)
    before = {p: p.read_bytes() for home in bridge.homes.values() for p in home.rglob("*.md")}

    async def go(client):
        resp = await client.get("/cockpit/v0/bots/hermes/summary", headers=auth(device_key))
        body = await resp.json()
        writes = []
        for method in ("POST", "PUT", "PATCH", "DELETE"):
            r = await client.request(method, "/cockpit/v0/bots/hermes/summary", headers=auth(device_key),
                                     json={"summary": "overwrite"})
            writes.append(r.status)
        unknown = await client.get("/cockpit/v0/bots/nobody/summary", headers=auth(device_key))
        return resp.status, body, writes, unknown.status

    status, body, writes, unknown = run(_with(app, None, go))
    assert status == 200
    assert body["summary"] == ("Notes:\n- Custodian of Cockpit.\n- Likes the radio quiet.\n\n"
                               "About Burooj:\n- Burooj drives a delivery route.")
    assert body["entries"] == 3 and body["truncated"] is False
    assert writes == [405, 405, 405, 405]
    assert unknown == 404
    # No route of any method writes there, and nothing on disk changed.
    methods = {r.method for r in app.router.routes() if r.resource.canonical.endswith("/summary")}
    assert methods <= {"GET", "HEAD"}
    assert before == {p: p.read_bytes() for home in bridge.homes.values() for p in home.rglob("*.md")}
    check_fixture("bot-summary.json", body)


def test_a_long_memory_is_capped(tmp_path):
    home = tmp_path / "bot"
    (home / "memories").mkdir(parents=True)
    (home / "memories" / "MEMORY.md").write_text("\n§\n".join("x" * 900 for _ in range(10)), "utf-8")
    out = live.read_summary(home)
    assert out["truncated"] is True and out["entries"] == 10
    assert len(out["summary"]) == live.MAX_SUMMARY_CHARS == 4_000
    assert out["summary"].endswith("…")
    assert live.read_summary(tmp_path / "none") == {"summary": "", "entries": 0, "truncated": False}


def test_the_ellipsis_only_uses_space_when_the_summary_needs_it(tmp_path):
    home = _memories(tmp_path)["otto"]
    full = live.read_summary(home)
    assert live.read_summary(home, limit=len(full["summary"])) == full
    assert live.read_summary(home, limit=1)["summary"] == "…"
    assert live.read_summary(home, limit=0)["summary"] == ""


# Radio's own conversation ------------------------------------------------------------------------

LINES = [{"speaker": "burooj", "text": "How was your morning?"},
         {"speaker": "live_voice", "text": "Quiet, thanks. Yours?"}]


def test_radio_keeps_its_own_conversation_and_no_bot_gets_it(tmp_path):
    """A live call's transcript is Radio's: kept in the plugin's log as its own conversation (ADR 0004), never in
    a bot's history or a Hermes Agent session, and it starts nothing."""
    app, device_key, hub, bridge = _setup(tmp_path)

    async def go(client):
        body = {"client_message_id": "call1-live-1", "lines": LINES}
        first = await client.post("/cockpit/v0/live/transcript", json=body, headers=auth(device_key))
        again = await client.post("/cockpit/v0/live/transcript", json=body, headers=auth(device_key))
        page = await hub.log.page(contract.RADIO_CONVERSATION)
        bots = {b: (await (await client.get(f"/cockpit/v0/bots/{b}/history", headers=auth(device_key))).json())
                for b in ("otto", "hermes")}
        return first.status, await first.json(), again.status, await again.json(), page, bots

    status, body, again_status, again, page, bots = run(_with(app, None, go))
    assert status == 202 and body["duplicate"] is False and body["conversation"] == "radio"
    assert again_status == 202 and again["duplicate"] is True
    rows = [(m["message_id"], m["role"], m["text"], m["kind"]) for m in page["messages"]]
    assert rows == [("call1-live-1.0", "user", "How was your morning?", "voice_turn"),
                    ("call1-live-1.1", "assistant", "Quiet, thanks. Yours?", "live_voice")]
    # No bot's conversation has it, nothing went to a bot, and no turn ran.
    assert all(b["messages"] == [] for b in bots.values())
    assert bridge.sent == []
    assert all(hub.replay(b["id"]) == [] for b in BOTS_WITH_HERMES)
    assert [e["type"] for e in hub.replay("radio")] == [
        contract.MESSAGE_USER, contract.MESSAGE_DELTA, contract.MESSAGE_COMPLETED]
    # And no route writes into a bot's session any more: the bridge isn't asked, and the old path is gone.
    assert not hasattr(bridge, "append_transcript")
    assert not any(r.resource.canonical.endswith("/transcript") and "/bots/" in r.resource.canonical
                   for r in app.router.routes())
    check_fixture("transcript-appended.json", body)
    # No route reads it back: no client needs one yet (PR #36 round 2).
    assert not any(r.resource.canonical.endswith("/live/history") for r in app.router.routes())


async def _append(client, device, key, lines=LINES):
    response = await client.post("/cockpit/v0/live/transcript", headers=auth(device),
                                 json={"client_message_id": key, "lines": lines})
    return response.status, await response.json()


@pytest.mark.parametrize("skip", [0, 1])
def test_transcript_rolls_back_a_silently_skipped_line_then_survives_a_lost_answer(tmp_path, skip):
    path = tmp_path / "history.db"
    app, device, hub, _ = _setup(tmp_path / "first", history_path=path)
    pushed = []
    hub.add_listener(pushed.append)

    async def go(client):
        with closing(sqlite3.connect(path)) as db:
            db.execute(f"CREATE TRIGGER skip BEFORE INSERT ON messages WHEN NEW.message_id = 'batch.{skip}' "
                       "BEGIN SELECT RAISE(IGNORE); END")
            status, body = await _append(client, device, "batch")
            assert status == 503 and body["error"]["code"] == "history_unavailable"
            assert db.execute("SELECT count(*) FROM messages").fetchone() == (0,)
            assert not hub.replay("radio") and not pushed
            db.execute("DROP TRIGGER skip")
            await _append(client, device, "batch")  # lose the answer, then restart the gateway
            assert db.execute("SELECT count(*) FROM messages WHERE complete = 1").fetchone() == (2,)
            assert not pushed

    with closing(hub.log):
        run(_with(app, None, go))
    app, device, hub, _ = _setup(tmp_path / "again", history_path=path)
    with closing(hub.log):
        status, body = run(_with(app, None, lambda client: _append(client, device, "batch")))
        assert status == 202 and body["duplicate"] is True and not hub.replay("radio")


@pytest.mark.parametrize("legacy_key,count", [("old", 2), ("reopened", 2), ("head", 1),
                                              ("delta", 2), ("tail", 2), ("head", 2)])
def test_transcript_retry_never_infers_batch_completion_from_legacy_lines(tmp_path, legacy_key, count):
    path = tmp_path / "history.db"
    old = EventHub(log=MessageLog(path))
    for key in ("old", "delta", "reopened", "tail", "head"):
        if key != "tail":
            old.publish("radio", contract.MESSAGE_USER, {"message_id": key + ".0", "kind": contract.VOICE_TURN,
                                                        "text": LINES[0]["text"]})
        if key == "head":
            continue  # Legacy writer stopped after storing just the caller.
        event = contract.MESSAGE_DELTA if key in ("delta", "reopened") else contract.MESSAGE_COMPLETED
        old.publish("radio", event, {"message_id": key + ".1", "kind": contract.LIVE_VOICE, "text": LINES[1]["text"]})
    old.log.close()
    with closing(sqlite3.connect(path)) as db:
        # A pre-upgrade restart marked even an unfinished delta complete.
        db.execute("UPDATE messages SET complete = 1 WHERE message_id = 'reopened.1'")
        db.commit()
    app, device, hub, _ = _setup(tmp_path, history_path=path)

    async def go(client):
        before = await hub.log.page("radio")
        # Even matching text cannot establish how many lines the old writer meant to store.
        status, body = await _append(client, device, legacy_key, LINES[:count])
        assert status == 409 and body["error"]["code"] == "idempotency_key_conflict"
        assert await hub.log.page("radio") == before
        assert not hub.replay("radio")

    with closing(hub.log):
        run(_with(app, None, go))


@pytest.mark.parametrize("damage", ["shorten", "replace", "delete", "extend", "role", "prefix"])
def test_committed_transcript_requires_its_original_length_and_lines(tmp_path, damage):
    path = tmp_path / "history.db"
    app, device, hub, _ = _setup(tmp_path, history_path=path)

    async def go(client):
        assert (await _append(client, device, "new"))[0] == 202
        events = hub.replay("radio")
        with closing(sqlite3.connect(path)) as db:
            if damage == "shorten":
                db.execute("DELETE FROM messages WHERE message_id = 'new.1'")
            if damage == "delete":
                db.execute("DELETE FROM messages")
            db.commit()
        attempts = {"shorten": LINES[:1], "replace": [dict(LINES[0], text="Other"), LINES[1]],
                    "delete": LINES, "extend": LINES + LINES, "prefix": LINES[:1],
                    "role": [dict(LINES[0], speaker="live_voice"), LINES[1]]}
        before = await hub.log.page("radio")
        status, body = await _append(client, device, "new", attempts[damage])
        assert status == 409 and body["error"]["code"] == "idempotency_key_conflict"
        assert await hub.log.page("radio") == before and hub.replay("radio") == events

    with closing(hub.log):
        run(_with(app, None, go))


def test_transcript_requires_a_marker_in_the_same_commit(tmp_path):
    path = tmp_path / "history.db"
    app, device, hub, _ = _setup(tmp_path, history_path=path)

    async def go(client):
        with closing(sqlite3.connect(path)) as db:
            db.execute("CREATE TRIGGER skip BEFORE INSERT ON log_meta BEGIN SELECT RAISE(IGNORE); END")
            status, body = await _append(client, device, "missing")
            assert status == 503 and body["error"]["code"] == "history_unavailable"
            assert db.execute("SELECT count(*) FROM messages").fetchone() == (0,)
            assert not hub.replay("radio")
            db.execute("DROP TRIGGER skip")
            assert (await _append(client, device, "missing"))[0] == 202

    with closing(hub.log):
        run(_with(app, None, go))


def test_cancelled_request_still_publishes_the_committed_transcript_once(tmp_path):
    app, device, hub, _ = _setup(tmp_path, history_path=tmp_path / "history.db")
    original = hub.log.append_transcript

    async def go(client):
        # Cancel the handler just as the worker returns a committed batch. The retry
        # must not have to repair the stream, even if the request's socket is gone.
        async def cancel_after_commit(ids, rows):
            result = await original(ids, rows)
            request.cancel()
            await asyncio.sleep(0)
            return result

        class Request:
            async def json(self):
                return {"client_message_id": "cancel", "lines": LINES}

        handler = next(r.handler for r in app.router.routes() if r.resource.canonical.endswith("/live/transcript"))
        hub.log.append_transcript = cancel_after_commit
        request = asyncio.create_task(handler(Request()))
        with pytest.raises(asyncio.CancelledError):
            await request
        hub.log.append_transcript = original
        status, body = await _append(client, device, "cancel")
        assert status == 202 and body["duplicate"] is True
        assert len(hub.replay("radio")) == 3
        assert len((await hub.log.page("radio"))["messages"]) == 2

    with closing(hub.log):
        run(_with(app, None, go))


@pytest.mark.parametrize("changed", [False, True])
def test_concurrent_transcript_appends_share_one_commit_across_gateways(tmp_path, changed):
    path = tmp_path / "history.db"
    first, key1, hub1, _ = _setup(tmp_path / "one", history_path=path)
    second, key2, hub2, _ = _setup(tmp_path / "two", history_path=path)
    other = [dict(LINES[0], text="Other"), LINES[1]] if changed else LINES

    async def race():
        return await asyncio.gather(
            _with(first, None, lambda client: _append(client, key1, "same", LINES)),
            _with(second, None, lambda client: _append(client, key2, "same", other)))

    with closing(hub1.log), closing(hub2.log):
        answers = run(race())
    assert sorted(status for status, _ in answers) == [202, 409 if changed else 202]
    assert sorted(len(hub.replay("radio")) for hub in (hub1, hub2)) == [0, 3]
    winner, = [lines for (_, body), lines in zip(answers, (LINES, other)) if body.get("duplicate") is False]
    if not changed:
        assert any(body.get("duplicate") is True for _, body in answers)
    with closing(sqlite3.connect(path)) as db:
        rows = db.execute("SELECT text FROM messages WHERE bot = 'radio' ORDER BY position").fetchall()
        assert rows == [(line["text"],) for line in winner]


def test_a_bad_transcript_is_refused(tmp_path):
    app, device_key, hub, _bridge = _setup(tmp_path)

    async def go(client):
        out = []
        for body in [
            {"client_message_id": "c1", "lines": []},
            {"client_message_id": "c1", "lines": [{"speaker": "otto", "text": "hi"}]},
            {"client_message_id": "c1", "lines": [{"speaker": "burooj", "text": "   "}]},
            {"lines": LINES},
        ]:
            resp = await client.post("/cockpit/v0/live/transcript", json=body, headers=auth(device_key))
            out.append((resp.status, (await resp.json())["error"]["code"]))
        return out

    out = run(_with(app, None, go))
    assert out == [(400, "bad_request")] * 4
    assert hub.replay("radio") == []


def test_a_bot_called_radio_would_share_its_key_so_the_transcript_is_refused(tmp_path):
    app, device_key, hub, _bridge = _setup(tmp_path, bots=BOTS + [contract.bot("radio", "Radio")])

    async def go(client):
        resp = await client.post("/cockpit/v0/live/transcript", json={"client_message_id": "c1", "lines": LINES},
                                 headers=auth(device_key))
        return resp.status, await resp.json()

    status, body = run(_with(app, None, go))
    assert status == 409 and body["error"]["code"] == "radio_name_taken"
    assert hub.replay("radio") == []


def test_config_problems_keep_the_defaults():
    settings, problems = live.from_config({"ttl_seconds": 5, "persona_name": "", "context_bots": 3})
    assert settings.ttl_seconds == live.DEFAULT_TTL and settings.persona == live.Persona()
    assert settings.persona.name == "Radio" and settings.persona.context_bots == ()
    assert len(problems) == 3
    assert live.from_config(None) == (live.Settings(), [])


def test_nonblank_model_and_voice_names_reach_the_provider_even_if_misspelled(tmp_path):
    settings, problems = live.from_config({"model": " unknown-model ", "voice": " unknown-voice "})
    assert problems == []
    fake = FakeOpenAI()
    fake.status, fake.error = 400, {"type": "invalid_request_error"}
    status, _, _ = _credential_call(tmp_path, fake, settings=settings)
    session = fake.requests[0][1]["session"]
    assert session["model"] == "unknown-model"
    assert session["audio"]["output"]["voice"] == "unknown-voice"
    assert status == 503
