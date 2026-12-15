"""Live mode inside a Hermes Agent test setup (T-225): appending a call's lines writes the bot's session and
hands the gateway nothing, so no run starts; the memory summary reads the profile's own memory files."""

from __future__ import annotations

import inspect

import pytest

from .conftest import requires_hermes, run
from .test_adapter_hermes import _build_adapter

pytestmark = requires_hermes

LINES = [{"speaker": "burooj", "text": "How was your morning?"},
         {"speaker": "live_voice", "text": "Quiet, thanks. Yours?"}]


class RecordingStore:
    """Hermes Agent's AsyncSessionStore, as the adapter uses it: the session for a source, and rows appended."""

    def __init__(self):
        self.sessions: list = []
        self.rows: list[tuple[str, dict]] = []

    async def get_or_create_session(self, source, force_new=False, touch_activity=True):
        self.sessions.append((source.chat_id, source.profile, touch_activity))
        from types import SimpleNamespace
        return SimpleNamespace(session_id=f"s_{source.chat_id}")

    async def append_to_transcript(self, session_id, message, skip_db=False):
        self.rows.append((session_id, message))


@pytest.fixture
def adapter(test_home, tmp_path):
    a = _build_adapter(test_home, tmp_path)
    a.gateway_runner.async_session_store = RecordingStore()
    yield a
    a.hub.log.close()


def test_appending_writes_the_session_and_runs_nothing(adapter):
    store = adapter.gateway_runner.async_session_store
    out = run(adapter.append_transcript("otto", LINES, "call1-live-1"))
    assert out == {"appended": 2}
    # The bot's own session (Otto's profile), without counting as Burooj's activity.
    assert store.sessions == [("otto", "otto", False)]
    roles = [(sid, row["role"], row["content"]) for sid, row in store.rows]
    assert roles == [("s_otto", "user", "How was your morning?"),
                     ("s_otto", "assistant", "(Hermes, the live voice on Burooj's call, said:) Quiet, thanks. Yours?")]
    # Nothing was handed to the gateway: no message, so no run.
    assert adapter.received == []


def test_a_bot_mid_turn_or_without_a_route_takes_no_lines(adapter):
    from cockpit.live_routes import BotBusy
    from cockpit.server import BotNotRouted, UnknownBot

    adapter._turn_ids["otto"] = "t_running"
    with pytest.raises(BotBusy):
        run(adapter.append_transcript("otto", LINES, "c1"))
    with pytest.raises(BotNotRouted):
        run(adapter.append_transcript("cook", LINES, "c2"))  # cook has no cockpit route
    with pytest.raises(UnknownBot):
        run(adapter.append_transcript("nobody", LINES, "c3"))
    assert adapter.gateway_runner.async_session_store.rows == []


def test_the_memory_summary_reads_the_profiles_memory(adapter, test_home):
    memories = test_home / "profiles" / "otto" / "memories"
    memories.mkdir(parents=True, exist_ok=True)
    (memories / "MEMORY.md").write_text("Tududi is the task list.\n§\nBurooj prefers short answers.", "utf-8")
    out = run(adapter.memory_summary("otto"))
    assert out["summary"] == "Notes:\n- Tududi is the task list.\n- Burooj prefers short answers."
    assert out["entries"] == 2


def test_hermes_agent_still_has_what_the_append_uses():
    """Drift pin: the session store methods and arguments ``append_transcript`` calls."""
    from gateway.session import SessionStore
    from gateway.run import GatewayRunner

    assert "touch_activity" in inspect.signature(SessionStore.get_or_create_session).parameters
    assert {"session_id", "message"} <= set(inspect.signature(SessionStore.append_to_transcript).parameters)
    assert isinstance(inspect.getattr_static(GatewayRunner, "async_session_store"), property)
