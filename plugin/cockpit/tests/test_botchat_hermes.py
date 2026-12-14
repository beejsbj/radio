"""Bot Chat inside a Hermes Agent test setup (T-268): the drift guard on every Hermes Agent internal the link
uses, the link's conversation with the gateway (played by a fake client), and Bot Chat hidden, not broken,
when an internal is missing.

No test here makes a session, least of all one titled "Bot Chat": Hermes Agent would rename a plugin-made one
aside. The session store is stubbed where a store is needed.
"""

from __future__ import annotations

import asyncio
import inspect
import json
import logging
import re
from contextlib import asynccontextmanager, contextmanager
from pathlib import Path

import pytest

from .conftest import requires_hermes, run

pytestmark = requires_hermes


# 5. The drift guard: each internal the link uses is still there, in the shape the link uses it --------------

def test_this_hermes_agent_has_every_internal_the_bot_chat_link_uses():
    from cockpit import botchat_link
    assert botchat_link.missing() is None


def _params(fn) -> list[str]:
    return list(inspect.signature(fn).parameters)


def test_the_gateway_dial_is_shaped_as_the_link_calls_it():
    from hermes_cli import gateway_client
    from hermes_cli.gateway_runtime import discover_gateway_endpoint
    from websockets.asyncio.client import connect

    assert _params(discover_gateway_endpoint)[:1] == ["profile_home"]
    assert "timeout" in _params(discover_gateway_endpoint)
    assert _params(gateway_client._session_ticket)[:2] == ["home", "endpoint"]
    # The policy ``outside_restart_wait()`` sets: the link asks for it on every ticket.
    assert "refuse_restart_wait" in _params(gateway_client._session_ticket)
    assert '"restart_wait": "refuse"' in inspect.getsource(gateway_client._session_ticket)
    # The reason a refusal names is ``str(exc)``; ``code`` is the JSON-RPC number.
    refusal = gateway_client.GatewayRPCError("permission_denied", -32000)
    assert str(refusal) == "permission_denied" and refusal.code == -32000
    assert _params(gateway_client.gateway_ws_target) == ["endpoint", "ticket"]
    assert _params(gateway_client.gateway_owner_keepalive) == ["url"]
    assert {"subprotocols", "open_timeout", "max_size", "proxy"} <= set(_params(connect))
    client = gateway_client.GatewayClient(object())
    assert hasattr(client, "events") and inspect.iscoroutinefunction(client.rpc)
    assert _params(gateway_client.GatewayClient.rpc)[:2] == ["self", "method"]
    assert isinstance(gateway_client.GATEWAY_WS_PROTOCOL, str) and gateway_client.DEFAULT_MAX_FRAME_BYTES > 0
    # The discovery answer the link reads.
    from hermes_cli.gateway_runtime import GatewayDiscovery
    assert {"state", "endpoint"} <= {f for f in GatewayDiscovery.__dataclass_fields__}


def test_no_two_sessions_can_hold_the_title_bot_chat():
    """Why Radio needs no rule for two Bot Chats: the store keeps titles unique."""
    from persistence.sqlite import _schema
    assert "CREATE UNIQUE INDEX IF NOT EXISTS idx_sessions_title_unique ON sessions(title)" in inspect.getsource(_schema)


REFUSALS = json.loads((Path(__file__).parent / "gateway_refusals.json").read_text("utf-8"))


def test_each_refusal_frame_radio_is_tested_against_is_still_one_the_gateway_writes():
    """The frames in ``gateway_refusals.json`` were copied from Hermes Agent's source: each line they came
    from must still be there, or the fixture no longer says what the gateway sends."""
    import gateway
    root = Path(gateway.__file__).parent.parent
    sources = [REFUSALS["route"]] + [f["source"] for f in REFUSALS["frames"] if f["source"]]
    gone = [(s["file"], s["line"]) for s in sources if s["line"] not in (root / s["file"]).read_text("utf-8")]
    assert gone == [], (
        f"Hermes Agent no longer has these lines: {gone}. Read the file at its new version and find where it now "
        "writes that refusal (or that it no longer does). Update the frame's 'line' and 'error' in "
        "gateway_refusals.json to match, and check the reason is still in or out of PERMANENT_REASONS "
        "(botchat_link.py) as its meaning says: for good, or may pass.")


def test_the_session_store_finds_a_bot_chat_by_its_exact_title_as_the_link_asks():
    import persistence_assembly
    from bots.roster_probe import BOT_CHAT_TITLE
    from cockpit.botchat import TITLE
    from persistence.conversation.lineage import LineageRepository
    from persistence.conversation.sessions import SessionRepository

    assert BOT_CHAT_TITLE == TITLE == "Bot Chat"
    assert _params(persistence_assembly.open_persistence_reader)[:1] == ["target"]
    assert "home" in _params(persistence_assembly.profile_scope)
    assert _params(persistence_assembly.store_exists) == ["scope"]
    assert _params(SessionRepository.get_by_title) == ["self", "title"]
    assert _params(LineageRepository.tip) == ["self", "session_id"]


def test_the_gateway_verbs_take_and_give_what_the_link_uses():
    from tui_gateway.contracts.canonical_sessions import (CanonicalResumeParams, CanonicalSnapshot,
                                                          CanonicalSubmitParams)
    from tui_gateway.contracts.common import TranscriptMessage

    assert {"session_id", "omit_messages"} <= set(CanonicalResumeParams.model_fields)
    assert {"session_id", "text", "submission_id"} <= set(CanonicalSubmitParams.model_fields)
    assert {"messages", "stored_session_id", "running"} <= set(CanonicalSnapshot.model_fields)
    assert {"role", "text", "row_id", "timestamp", "display_kind", "display_metadata"} <= set(TranscriptMessage.model_fields)


def test_the_gateway_still_stamps_a_submission_id_on_the_row_it_stores():
    """How a row in the session is matched to the message Radio sent: the gateway keeps the submit's
    ``submission_id`` in the user row's display metadata."""
    from gateway import response_filters, session_controls, session_display

    assert "admission_submission" in inspect.getsource(response_filters.persisted_user_metadata_for_event)
    assert "'submission_id'" in inspect.getsource(session_display.admission_submission)
    submission = inspect.getsource(session_controls)
    assert "params.get('submission_id')" in submission


def test_message_agent_still_signs_a_bot_message_the_way_radio_reads_it():
    from cockpit.botchat import _FROM_BOT
    from tools import message_agent_tool

    source = inspect.getsource(message_agent_tool)
    line = re.search(r'signature = f"(Message from .*?: )"', source)
    assert line is not None, "message_agent's signature line moved"
    # Fill the f-string's two holes the way it does: a display name, then a handle.
    example = re.sub(r"\(@\{[^}]*\}\)", "(@librarian)", line.group(1))
    example = re.sub(r"\{.*\}(?= \(@librarian\))", "Librarian", example)
    signed = _FROM_BOT.match(example + "hello")
    assert signed is not None and signed.group("name") == "Librarian" and signed.group("handle") == "librarian"


def test_the_machinery_rows_radio_labels_as_notices_are_the_gateways():
    from cockpit.botchat import MACHINERY_KINDS
    from gateway.response_filters import MACHINERY_DISPLAY_KINDS
    assert MACHINERY_KINDS == MACHINERY_DISPLAY_KINDS


def test_the_event_names_the_link_reads_are_the_gateways():
    from hermes_cli import gateway_chat_view
    source = inspect.getsource(gateway_chat_view.GatewayChatView._dispatch_event)
    assert '"message.delta"' in source and '"message.complete"' in source


# The link against a fake gateway client -----------------------------------------------------------

class FakeClient:
    def __init__(self, snapshots):
        self.calls: list[tuple[str, dict]] = []
        self.events: asyncio.Queue = asyncio.Queue()
        self._snapshots = list(snapshots)

    async def rpc(self, method, **params):
        self.calls.append((method, params))
        if method == "session.resume":
            return self._snapshots.pop(0) if len(self._snapshots) > 1 else self._snapshots[0]
        if method == "prompt.submit":
            return {"admission_id": "adm_1", "status": "queued"}
        raise AssertionError(f"the link called {method}")


def _link(client, current=None):
    """The link with its dial replaced by ``client``; ``find`` answers ``current["ref"]`` (the Bot Chat the
    store holds now), by default the one the tests follow."""
    from cockpit.botchat import Ref
    from cockpit.botchat_link import HermesBotChatLink

    async def homes():
        return {"otto": Path("/nonexistent/profiles/otto")}

    link = HermesBotChatLink(homes)
    current = current if current is not None else {"ref": Ref("sess_tip", "sess_root")}

    @asynccontextmanager
    async def connect(bot_id):
        assert bot_id == "otto"
        yield client

    async def find(bot_id):
        return current["ref"]

    link._connect = connect
    link.find = find
    return link


def _snapshot(rows, running=False):
    return {"session_id": "rt_1", "stored_session_id": "sess_tip", "messages": rows, "running": running}


ROWS = [{"role": "user", "text": "hello", "row_id": 1}]


def _only_resume_by_id_and_submit(calls):
    assert {m for m, _p in calls} <= {"session.resume", "prompt.submit"}
    assert all("title" not in p and p.get("session_id") for _m, p in calls)


def test_the_link_reads_a_transcript_by_resuming_the_session_by_id():
    from cockpit.botchat import Ref
    client = FakeClient([_snapshot(ROWS)])
    rows = run(_link(client).transcript("otto", Ref("sess_tip", "sess_root")))
    assert rows == ROWS
    assert client.calls == [("session.resume", {"session_id": "sess_tip", "omit_messages": False})]
    _only_resume_by_id_and_submit(client.calls)


def test_the_link_submits_once_with_the_gateways_idempotency_key_on_a_socket_that_resumed_the_session():
    from cockpit.botchat import Ref
    client = FakeClient([_snapshot([])])
    run(_link(client).submit("otto", Ref("sess_tip", "sess_root"), "hi", "cockpit:c1"))
    assert client.calls == [
        ("session.resume", {"session_id": "sess_tip", "omit_messages": True}),
        ("prompt.submit", {"session_id": "sess_tip", "text": "hi", "submission_id": "cockpit:c1"}),
    ]
    _only_resume_by_id_and_submit(client.calls)


def test_the_link_follows_the_session_partials_mark_it_working_and_a_completion_reads_it_again(monkeypatch):
    from cockpit import botchat_link
    from cockpit.botchat import Ref
    monkeypatch.setattr(botchat_link, "SETTLE_SECONDS", 0.01)
    more = ROWS + [{"role": "assistant", "text": "hi", "row_id": 2}]
    client = FakeClient([_snapshot(ROWS, running=True), _snapshot(more)])

    def frame(kind, session="sess_tip"):
        return {"jsonrpc": "2.0", "method": "event", "params": {"session_id": session, "type": kind, "payload": {}}}

    async def go():
        updates = []
        watch = _link(client).watch("otto", Ref("sess_tip", "sess_root"))
        updates.append(await watch.__anext__())
        client.events.put_nowait(frame("message.delta", session="someone_else"))  # another session: ignored
        client.events.put_nowait(frame("message.delta"))
        updates.append(await watch.__anext__())
        client.events.put_nowait(frame("message.complete"))
        updates.append(await watch.__anext__())
        client.events.put_nowait(ConnectionError("gone"))  # GatewayClient queues its failure
        with pytest.raises(StopAsyncIteration):
            await watch.__anext__()
        return updates

    updates = run(go())
    assert [(u.rows, u.working) for u in updates] == [(ROWS, True), (None, True), (more, False)]
    assert [m for m, _p in client.calls] == ["session.resume", "session.resume"]
    _only_resume_by_id_and_submit(client.calls)


class FrameSocket:
    """A gateway socket that answers ``session.resume`` and refuses ``prompt.submit`` with ``error``, the
    way the gateway writes the frame: the real ``GatewayClient`` reads it."""

    def __init__(self, error):
        from websockets.protocol import State
        self.state = State.OPEN
        self._error = error
        self._in: asyncio.Queue = asyncio.Queue()

    async def send(self, raw):
        request = json.loads(raw)
        if request["method"] == "prompt.submit":
            answer = {"error": self._error}
        else:
            answer = {"result": _snapshot([])}
        self._in.put_nowait(json.dumps({"jsonrpc": "2.0", "id": request["id"], **answer}))

    def __aiter__(self):
        return self

    async def __anext__(self):
        return await self._in.get()


@pytest.mark.parametrize("frame", REFUSALS["frames"], ids=[f["name"] for f in REFUSALS["frames"]])
def test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good(frame):
    """Real refusal frames, through Hermes Agent's own client and ``rpc_error``: only a short list of reasons
    is for good. Anything else, a reason Radio has never seen included, may pass, so the app sends again."""
    from hermes_cli.gateway_client import GatewayClient
    from cockpit.botchat import LinkFailed, Ref, Refused
    from cockpit.botchat_link import HermesBotChatLink

    async def go():
        async with GatewayClient(FrameSocket(frame["error"])) as client:
            link = _link(client)
            await link.submit("otto", Ref("sess_tip", "sess_root"), "secret words", "cockpit:c1")

    with pytest.raises(LinkFailed) as raised:
        run(go())
    refused = raised.value
    assert isinstance(refused, Refused) is (frame["expect"] != "not_now")
    if frame["expect"] == "conflict":
        assert refused.reason == "admission_conflict"
    # Only the bounded reason code travels: never the frame's free text or its detail.
    assert re.fullmatch(r"[A-Za-z0-9_]{1,80}", str(refused))
    assert "secret words" not in str(refused) and "still starting" not in str(refused)


def test_a_gateway_refusing_the_socket_itself_is_a_passing_failure(monkeypatch, tmp_path):
    """A restart's after-turn wait (or a drain) refuses the handshake with an HTTP status: a send or a
    history read then is a 503 the app retries, not a 500."""
    from hermes_cli import gateway_client, gateway_runtime
    from websockets.asyncio import client as ws_client
    from websockets.datastructures import Headers
    from websockets.exceptions import InvalidStatus
    from websockets.http11 import Response
    from cockpit.botchat import LinkFailed, Ref, Refused
    from cockpit.botchat_link import HermesBotChatLink

    class Discovery:
        state, endpoint = "ready", object()

    class Refusing:
        async def __aenter__(self):
            raise InvalidStatus(Response(403, "Forbidden", Headers()))

        async def __aexit__(self, *exc):
            return False

    monkeypatch.setattr(gateway_runtime, "discover_gateway_endpoint", lambda home, timeout: Discovery())
    monkeypatch.setattr(gateway_client, "_session_ticket", lambda home, endpoint, **kw: "ticket")
    monkeypatch.setattr(gateway_client, "gateway_ws_target", lambda endpoint, ticket: ("ws://127.0.0.1:9", []))
    monkeypatch.setattr(ws_client, "connect", lambda *a, **kw: Refusing())

    async def homes():
        return {"otto": tmp_path}

    link = HermesBotChatLink(homes)
    for call in (link.transcript("otto", Ref("sess_tip", "r")),
                 link.submit("otto", Ref("sess_tip", "r"), "secret words", "cockpit:c1")):
        with pytest.raises(LinkFailed) as raised:
            run(call)
        assert str(raised.value) == "InvalidStatus" and not isinstance(raised.value, Refused)


def test_a_lost_answer_is_a_passing_failure_named_by_its_type():
    from cockpit.botchat import LinkFailed, Ref, Refused

    class DroppingClient(FakeClient):
        async def rpc(self, method, **params):
            raise ConnectionResetError("the text of whatever was sent")

    with pytest.raises(LinkFailed) as raised:
        run(_link(DroppingClient([])).submit("otto", Ref("sess_tip", "r"), "secret words", "cockpit:c1"))
    assert str(raised.value) == "ConnectionResetError" and not isinstance(raised.value, Refused)


def test_the_link_asks_the_gateway_to_refuse_it_during_a_restarts_wait(monkeypatch, tmp_path):
    """Like ``outside_restart_wait()``: an open Radio stream must never hold a gateway restart behind it."""
    from hermes_cli import gateway_client, gateway_runtime
    from cockpit.botchat import LinkFailed, Ref
    from cockpit.botchat_link import HermesBotChatLink
    asked = {}

    class Discovery:
        state, endpoint = "ready", object()

    class Stop(Exception):
        pass

    def ticket(home, endpoint, **kwargs):
        asked.update(kwargs)
        raise Stop()

    monkeypatch.setattr(gateway_runtime, "discover_gateway_endpoint", lambda home, timeout: Discovery())
    monkeypatch.setattr(gateway_client, "_session_ticket", ticket)

    async def homes():
        return {"otto": tmp_path}

    with pytest.raises(LinkFailed):
        run(HermesBotChatLink(homes).transcript("otto", Ref("sess_tip", "sess_root")))
    assert asked == {"refuse_restart_wait": True}


@pytest.mark.parametrize("quiet", [False, True], ids=["after a change", "on a quiet poll"])
def test_the_watch_ends_when_the_bot_chat_is_no_longer_the_one_it_follows(monkeypatch, quiet):
    """Replaced, renamed aside or compacted to a new tip: the watcher then looks it up again."""
    from cockpit import botchat_link
    from cockpit.botchat import Ref
    monkeypatch.setattr(botchat_link, "SETTLE_SECONDS", 0.01)
    monkeypatch.setattr(botchat_link, "POLL_SECONDS", 0.05)
    client = FakeClient([_snapshot(ROWS)])
    current = {"ref": Ref("sess_tip", "sess_root")}

    async def go():
        watch = _link(client, current).watch("otto", Ref("sess_tip", "sess_root"))
        await watch.__anext__()
        current["ref"] = Ref("new_tip", "new_root")
        if not quiet:
            client.events.put_nowait({"method": "event", "params": {"session_id": "sess_tip",
                                                                     "type": "message.complete"}})
        with pytest.raises(StopAsyncIteration):
            await watch.__anext__()

    run(go())
    assert [m for m, _p in client.calls] == ["session.resume"]  # the old session is not read again


def test_the_link_never_starts_a_gateway_for_a_profile_whose_gateway_is_not_running(test_home):
    """The real dial, on a profile with no gateway: refused, and nothing is started for it."""
    from cockpit.botchat import LinkFailed, Ref
    from cockpit.botchat_link import HermesBotChatLink
    home = test_home / "profiles" / "otto"
    home.mkdir(parents=True, exist_ok=True)

    async def homes():
        return {"otto": home}

    with pytest.raises(LinkFailed):
        run(HermesBotChatLink(homes).transcript("otto", Ref("sess_tip", "sess_root")))
    assert not list(home.glob("**/*.pid")) and not list(home.glob("**/gateway*.sock"))


# Finding it: the session store, read-only, by exact title ---------------------------------------------

class StubStore:
    def __init__(self, titled):
        self.asked = []
        outer = self

        class Sessions:
            def get_by_title(self, title):
                outer.asked.append(title)
                return titled.get(title)

        class Lineage:
            def tip(self, session_id):
                return {"sess_root": "sess_tip"}.get(session_id, session_id)

        self.sessions, self.lineage = Sessions(), Lineage()


def _stub_store(monkeypatch, titled, exists=True):
    import persistence_assembly
    store = StubStore(titled)

    @contextmanager
    def reader(target, **_kw):
        yield store

    monkeypatch.setattr(persistence_assembly, "open_persistence_reader", reader)
    monkeypatch.setattr(persistence_assembly, "store_exists", lambda scope: exists)
    return store


def test_finding_a_bot_chat_reads_the_row_titled_bot_chat_and_resolves_its_tip(monkeypatch, tmp_path):
    from types import SimpleNamespace
    from cockpit.botchat import Ref
    from cockpit.botchat_link import find_in_store

    store = _stub_store(monkeypatch, {"Bot Chat": SimpleNamespace(session_id="sess_root")})
    assert find_in_store(tmp_path) == Ref(session_id="sess_tip", root_id="sess_root")
    assert store.asked == ["Bot Chat"]
    _stub_store(monkeypatch, {})
    assert find_in_store(tmp_path) is None
    _stub_store(monkeypatch, {"Bot Chat": SimpleNamespace(session_id="x")}, exists=False)
    assert find_in_store(tmp_path) is None


# Hidden, not broken, when an internal is missing ---------------------------------------------------------

@pytest.mark.parametrize("module,names,gone", [
    ("hermes_cli.gateway_client", ("GatewayClient", "renamed_helper"), "hermes_cli.gateway_client.renamed_helper"),
    ("hermes_cli.moved_gateway_client", ("GatewayClient",), "hermes_cli.moved_gateway_client"),
], ids=["a name renamed", "a module moved"])
def test_a_hermes_agent_missing_an_internal_hides_bot_chat_and_nothing_fails(test_home, tmp_path, monkeypatch, caplog,
                                                                            module, names, gone):
    from cockpit import botchat_link
    from .test_adapter_hermes import _build_adapter, _client_for

    monkeypatch.setitem(botchat_link.REQUIRED, module, names)
    assert botchat_link.missing() == gone
    with caplog.at_level(logging.WARNING):
        adapter = _build_adapter(test_home, tmp_path)
    try:
        assert adapter.bot_chats.available is False
        assert any("Bot Chat is hidden" in r.getMessage() and gone in r.getMessage() for r in caplog.records)
        key = adapter.keys.issue("radio-test")

        async def go():
            client = _client_for(adapter)
            await client.start_server()
            try:
                headers = {"Authorization": f"Bearer {key}"}
                bots = await (await client.get("/cockpit/v0/bots", headers=headers)).json()
                history = await client.get("/cockpit/v0/bots/otto/bot-chat/history", headers=headers)
                send = await client.post("/cockpit/v0/bots/otto/bot-chat/messages", headers=headers,
                                         json={"text": "hi", "client_message_id": "c1"})
                radio = await client.post("/cockpit/v0/bots/otto/messages", headers=headers,
                                          json={"text": "hi", "client_message_id": "c1"})
                return bots, history.status, send.status, radio.status
            finally:
                await client.close()

        bots, history, send, radio = run(go())
        assert bots["bots"] and all(b["bot_chat"] is False for b in bots["bots"])
        assert (history, send, radio) == (404, 404, 202)  # the Radio conversation is untouched
    finally:
        adapter.hub.log.close()


def test_with_every_internal_present_the_adapter_offers_bot_chat_and_lists_none_without_one(adapter_with_link):
    adapter, bots = adapter_with_link
    assert adapter.bot_chats.available is True
    assert [b["bot_chat"] for b in bots] == [False] * len(bots)  # the throwaway home has no session store


@pytest.fixture
def adapter_with_link(test_home, tmp_path):
    from .test_adapter_hermes import _build_adapter, _client_for
    adapter = _build_adapter(test_home, tmp_path)
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            return (await (await client.get("/cockpit/v0/bots", headers={"Authorization": f"Bearer {key}"})).json())["bots"]
        finally:
            await client.close()

    try:
        yield adapter, run(go())
    finally:
        adapter.hub.log.close()
