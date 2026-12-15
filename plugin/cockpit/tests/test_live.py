"""Live mode's contract (T-225): the credential, the memory summary and the transcript append, over HTTP, against a
scripted bridge and a fake OpenAI (no Hermes Agent, no network, no billing)."""

from __future__ import annotations

import re
from pathlib import Path

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract, live
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.live_routes import BotBusy
from cockpit.server import UnknownBot, create_app

from .conftest import FIXED_EPOCH, REPO_ROOT, check_fixture, fixed_clock, run
from .test_contract import BOTS, ScriptedBridge, auth

OPENAI_KEY = "sk-test-not-a-real-key-0123456789"
MINTED = "ek_test_short_lived_0001"


class LiveBridge(ScriptedBridge):
    """The scripted bridge, with memories on disk and a session it appends to."""

    def __init__(self, hub, homes: dict[str, Path]):
        super().__init__(hub)
        self.homes = homes
        self.appended: list[tuple[str, list, str]] = []
        self.busy: set[str] = set()

    async def memory_summary(self, bot_id):
        if bot_id not in self.homes:
            raise UnknownBot(bot_id)
        return live.read_memory(self.homes[bot_id])

    async def append_transcript(self, bot_id, lines, client_message_id):
        if bot_id in self.busy:
            raise BotBusy(bot_id)
        self.appended.append((bot_id, lines, client_message_id))
        return {"appended": len(lines)}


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


def _setup(tmp_path, *, key=OPENAI_KEY, settings=None, openai_url=None):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    device_key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    bridge = LiveBridge(hub, _memories(tmp_path))

    async def bots():
        return BOTS_WITH_HERMES

    bridge.list_bots = bots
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
    assert request["session"]["model"] == live.DEFAULT_MODEL
    check_fixture("live-credential.json", {**body, "credential": "ek_…"})


def test_the_persona_speaks_with_its_own_memory_and_the_bots(tmp_path):
    fake = FakeOpenAI()
    _credential_call(tmp_path, fake)
    prompt = fake.requests[0][1]["session"]["instructions"]
    assert prompt.startswith("You are Hermes,")  # today's default
    assert "Likes the radio quiet." in prompt and "Burooj drives a delivery route." in prompt
    assert "Tududi is the task list." in prompt  # Otto's, the bot on the call
    assert "Never say something is done" in prompt  # ADR 0002


def test_renaming_the_persona_is_one_setting(tmp_path):
    """Burooj may call the live voice Radio (T-225 design guard): the name and memory source come from config,
    and nothing in the prompt names Hermes."""
    settings, problems = live.from_config({"persona_name": "Radio", "memory_bot": "rose"})
    assert problems == []
    fake = FakeOpenAI()
    status, _headers, text = _credential_call(tmp_path, fake, settings=settings)
    assert status == 200 and '"name": "Radio"' in text.replace('":"', '": "')
    prompt = fake.requests[0][1]["session"]["instructions"]
    assert prompt.startswith("You are Radio,")
    assert "Hermes" not in prompt and "Custodian of Cockpit." not in prompt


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


# The memory summary -------------------------------------------------------------------------------


def test_the_memory_summary_is_read_only(tmp_path):
    app, device_key, _hub, bridge = _setup(tmp_path)
    before = {p: p.read_bytes() for home in bridge.homes.values() for p in home.rglob("*.md")}

    async def go(client):
        resp = await client.get("/cockpit/v0/bots/hermes/memory", headers=auth(device_key))
        body = await resp.json()
        writes = []
        for method in ("POST", "PUT", "PATCH", "DELETE"):
            r = await client.request(method, "/cockpit/v0/bots/hermes/memory", headers=auth(device_key),
                                     json={"summary": "overwrite"})
            writes.append(r.status)
        unknown = await client.get("/cockpit/v0/bots/nobody/memory", headers=auth(device_key))
        return resp.status, body, writes, unknown.status

    status, body, writes, unknown = run(_with(app, None, go))
    assert status == 200
    assert body["summary"] == ("Notes:\n- Custodian of Cockpit.\n- Likes the radio quiet.\n\n"
                               "About Burooj:\n- Burooj drives a delivery route.")
    assert body["entries"] == 3 and body["truncated"] is False
    assert writes == [405, 405, 405, 405]
    assert unknown == 404
    # No route of any method writes there, and nothing on disk changed.
    methods = {r.method for r in app.router.routes() if r.resource.canonical.endswith("/memory")}
    assert methods <= {"GET", "HEAD"}
    assert before == {p: p.read_bytes() for home in bridge.homes.values() for p in home.rglob("*.md")}
    check_fixture("memory-summary.json", body)


def test_a_long_memory_is_capped(tmp_path):
    home = tmp_path / "bot"
    (home / "memories").mkdir(parents=True)
    (home / "memories" / "MEMORY.md").write_text("\n§\n".join("x" * 900 for _ in range(10)), "utf-8")
    out = live.read_memory(home)
    assert out["truncated"] is True and len(out["summary"]) <= live.MAX_SUMMARY_CHARS + 1
    assert live.read_memory(tmp_path / "none") == {"summary": "", "entries": 0, "truncated": False}


# The transcript append ----------------------------------------------------------------------------

LINES = [{"speaker": "burooj", "text": "How was your morning?"},
         {"speaker": "live_voice", "text": "Quiet, thanks. Yours?"}]


def test_appending_lands_in_history_and_starts_no_run(tmp_path):
    app, device_key, hub, bridge = _setup(tmp_path)

    async def go(client):
        body = {"client_message_id": "call1-live-1", "lines": LINES}
        first = await client.post("/cockpit/v0/bots/otto/transcript", json=body, headers=auth(device_key))
        again = await client.post("/cockpit/v0/bots/otto/transcript", json=body, headers=auth(device_key))
        page = await client.get("/cockpit/v0/bots/otto/history", headers=auth(device_key))
        return first.status, await first.json(), again.status, await again.json(), await page.json()

    status, body, again_status, again, page = run(_with(app, None, go))
    assert status == 202 and body["duplicate"] is False
    # The session got the lines once; the second post is the same append, answered without writing again.
    assert bridge.appended == [("otto", LINES, "call1-live-1")]
    assert again_status == 202 and again["duplicate"] is True
    rows = [(m["message_id"], m["role"], m["text"], m["kind"]) for m in page["messages"]]
    assert rows == [("call1-live-1.0", "user", "How was your morning?", "voice_turn"),
                    ("call1-live-1.1", "assistant", "Quiet, thanks. Yours?", "live_voice")]
    # No run: nothing was sent to the bot, and the stream says no turn started.
    assert bridge.sent == []
    types = [e["type"] for e in hub.replay("otto")]
    assert contract.TURN_STARTED not in types and contract.TURN_COMPLETED not in types
    check_fixture("transcript-appended.json", body)


def test_a_busy_bot_or_a_bad_append_is_refused(tmp_path):
    app, device_key, hub, bridge = _setup(tmp_path)
    bridge.busy.add("otto")

    async def go(client):
        out = []
        for path, body in [
            ("otto", {"client_message_id": "c1", "lines": LINES}),
            ("rose", {"client_message_id": "c1", "lines": []}),
            ("rose", {"client_message_id": "c1", "lines": [{"speaker": "otto", "text": "hi"}]}),
            ("rose", {"lines": LINES}),
            ("nobody", {"client_message_id": "c1", "lines": LINES}),
        ]:
            resp = await client.post(f"/cockpit/v0/bots/{path}/transcript", json=body, headers=auth(device_key))
            out.append((resp.status, (await resp.json())["error"]["code"]))
        return out

    assert run(_with(app, None, go)) == [(409, "bot_busy"), (400, "bad_request"), (400, "bad_request"),
                                         (400, "bad_request"), (404, "unknown_bot")]
    assert bridge.appended == [] and hub.replay("otto") == []


def test_config_problems_keep_the_defaults():
    settings, problems = live.from_config({"ttl_seconds": 5, "persona_name": "", "memory_bot": 3})
    assert settings.ttl_seconds == live.DEFAULT_TTL and settings.persona == live.Persona()
    assert len(problems) == 3
    assert live.from_config(None) == (live.Settings(), [])
