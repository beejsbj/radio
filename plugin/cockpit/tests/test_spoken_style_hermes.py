"""Every bot Radio serves answers a call in spoken style (T-297, T-360), not only the one whose profile
happens to carry a ``spoken-style`` plugin.

The cockpit plugin hands the gateway a voice turn or a voice message with Hermes Agent's own
per-turn ephemeral system prompt (``MessageEvent.channel_prompt``) set, so the instruction depends on
no bot's profile. The profile tree here is a fake: one profile per bot Radio serves, none with a
plugin of its own, and a route for each."""

from __future__ import annotations

import pytest

from cockpit import contract
from cockpit.spoken_style import SPOKEN_STYLE_NOTE
from .conftest import requires_hermes, run
from .test_adapter_hermes import _build_adapter

pytestmark = requires_hermes

# Every bot the gateway serves for Radio, as a synthetic roster: the default profile plus one profile each.
BOT_PROFILES = ["otto", "rose", "cook", "accountant", "burooj-inc", "coach", "klaw", "librarian"]
QUESTION = "what can you help me with today?"


def _caps_length(note):
    """True when the note fixes a length: a count of sentences or words, or a word limit."""
    import re
    return bool(re.search(r"\b(?:\d+|one|two|three|four|five|six|seven|eight|nine|ten)\b[\w\s-]{0,24}\b(?:sentences?|words?|lines?|paragraphs?)\b", note, re.I)
                or re.search(r"\b(?:at most|no more than|up to|under|fewer than)\b[\w\s-]{0,16}\b(?:sentences?|words?)\b", note, re.I))


class AllRoutedRunner:
    """The gateway runner's profile matcher with a route for every bot in the fake profile tree."""

    def __init__(self, bots):
        from types import SimpleNamespace
        from gateway.profile_routing import parse_profile_routes
        routes = [{"name": f"cockpit-{bot}", "platform": "cockpit", "chat_id": bot, "profile": bot} for bot in bots]
        self.config = SimpleNamespace(multiplex_profiles=True, profile_routes=parse_profile_routes(routes))
        self._draining = False

    def _profile_name_for_source(self, source, adapter_profile=None):
        from gateway.profile_routing import match_profile_route
        route = match_profile_route(self.config.profile_routes, source.platform.value,
                                    chat_id=source.chat_id, adapter_profile=adapter_profile)
        return route.profile if route else None


@pytest.fixture
def served(test_home, tmp_path):
    """An adapter whose gateway serves the default profile and every profile in BOT_PROFILES. No profile
    has a spoken-style plugin: the tree holds only a config and a profile.yaml, as a new bot's would."""
    import yaml

    adapter = _build_adapter(test_home, tmp_path)
    for name in BOT_PROFILES:
        pdir = test_home / "profiles" / name
        pdir.mkdir(parents=True, exist_ok=True)
        (pdir / "config.yaml").write_text("{}\n")
        (pdir / "profile.yaml").write_text(yaml.safe_dump({"display_name": name.title()}))
        assert not (pdir / "plugins" / "spoken-style").exists()
    adapter.gateway_runner = AllRoutedRunner(BOT_PROFILES)
    yield adapter
    adapter.hub.log.close()


def _send(adapter, bot_id, kind, cid):
    run(adapter.send_text(bot_id, QUESTION, cid, kind))
    return adapter.received[-1]


def _served_bot_ids(adapter):
    return [b["id"] for b in run(adapter.list_bots())]


def test_the_fake_tree_serves_every_bot_with_a_route(served):
    assert sorted(_served_bot_ids(served)) == sorted([contract.DEFAULT_PROFILE_BOT_ID, *BOT_PROFILES])


@pytest.mark.parametrize("kind", contract.SPOKEN_KINDS)
def test_every_served_bot_gets_the_spoken_style_note_on_a_call_turn_and_a_voice_message(served, kind):
    bots = _served_bot_ids(served)
    assert len(bots) == len(BOT_PROFILES) + 1
    for n, bot in enumerate(bots):
        event = _send(served, bot, kind, f"{kind}-{n}")
        assert event.source.chat_id == bot
        assert event.channel_prompt, f"{bot}: no spoken style on a {kind}"
        assert "spoken aloud" in event.channel_prompt and "no lists" in event.channel_prompt
        assert event.channel_prompt == SPOKEN_STYLE_NOTE, f"{bot}: not the spoken style note on a {kind}"
        assert not _caps_length(event.channel_prompt), f"{bot}: the note caps the length on a {kind}"


def test_a_typed_message_to_every_served_bot_keeps_its_normal_style(served):
    from gateway.platforms.event import MessageType

    for n, bot in enumerate(_served_bot_ids(served)):
        event = _send(served, bot, contract.DEFAULT_MESSAGE_KIND, f"text-{n}")
        assert event.channel_prompt is None, f"{bot}: a typed message was given a style note"
        assert event.message_type == MessageType.TEXT


def test_the_note_rides_beside_the_words_never_in_them(served):
    """The transcript the bot receives and the history row hold only what Burooj said."""
    event = _send(served, "rose", contract.VOICE_TURN, "v-words")
    assert event.text == QUESTION
    rows = served.hub.log._page("rose", None, 50)["messages"]
    assert [(m["text"], m["kind"]) for m in rows if m["role"] == "user"] == [(QUESTION, "voice_turn")]
    assert "spoken aloud" not in str(rows)


def test_the_note_is_short_and_says_nothing_about_who_is_speaking():
    from cockpit.spoken_style import SPOKEN_STYLE_NOTE

    assert len(SPOKEN_STYLE_NOTE.split()) < 80
    assert "hermes" not in SPOKEN_STYLE_NOTE.lower()
