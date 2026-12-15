"""Live mode inside a Hermes Agent test setup (T-225): a bot's summary reads the profile's own memory files, and
nothing of a live call reaches a bot's Hermes Agent session (Radio keeps its transcript itself)."""

from __future__ import annotations

import pytest

from .conftest import requires_hermes, run
from .test_adapter_hermes import _build_adapter

pytestmark = requires_hermes


@pytest.fixture
def adapter(test_home, tmp_path):
    a = _build_adapter(test_home, tmp_path)
    yield a
    a.hub.log.close()


def test_the_bot_summary_reads_the_profiles_memory(adapter, test_home):
    memories = test_home / "profiles" / "otto" / "memories"
    memories.mkdir(parents=True, exist_ok=True)
    before = "Tududi is the task list.\n§\nBurooj prefers short answers."
    (memories / "MEMORY.md").write_text(before, "utf-8")
    out = run(adapter.bot_summary("otto"))
    assert out["summary"] == "Notes:\n- Tududi is the task list.\n- Burooj prefers short answers."
    assert out["entries"] == 2
    assert (memories / "MEMORY.md").read_text("utf-8") == before


def test_the_bot_summary_of_an_unknown_bot_is_refused(adapter):
    from cockpit.server import UnknownBot

    with pytest.raises(UnknownBot):
        run(adapter.bot_summary("nobody"))


def test_the_adapter_has_no_way_into_a_bots_session_for_a_live_call(adapter):
    """Radio's transcript is its own conversation (Burooj, 2026-12-15): the bridge offers no append."""
    assert not hasattr(adapter, "append_transcript")
