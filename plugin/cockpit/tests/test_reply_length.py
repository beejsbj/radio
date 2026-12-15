"""T-311: a spoken turn can ask for a long explanation or the short version, for that turn only. The app sends
``reply_length`` with the voice turn; the plugin turns it into that turn's spoken style, the per-turn
``channel_prompt`` (T-297). Driven through the real adapter and its HTTP route, with the gateway played by a stub."""

from __future__ import annotations

import json

from .conftest import FIXTURES, check_fixture, requires_hermes, run
from .test_adapter_hermes import _client_for, adapter  # noqa: F401  (the adapter fixture)

pytestmark = requires_hermes

SHORT_LIMIT = "one to three short sentences"

# A stand-in for a profile's own short-style note (Otto's `spoken-style` plugin, Burooj's, outside this repo), which
# Hermes Agent appends to the user message after his words on every voice turn. Written here from its description in
# the #44 review, not copied.
PROFILE_SHORT_NOTE = (
    "Answer like a phone call: one to three short sentences, plain words. If more detail would help, say so and "
    "offer to post it in text."
)


def _post(adapter, bodies):  # noqa: F811
    """POST each body to Otto's messages route; return each (status, body)."""
    key = adapter.keys.issue("radio-test")

    async def go():
        client = _client_for(adapter)
        await client.start_server()
        try:
            out = []
            for body in bodies:
                resp = await client.post("/cockpit/v0/bots/otto/messages",
                                         headers={"Authorization": f"Bearer {key}"}, json=body)
                out.append((resp.status, await resp.json()))
            return out
        finally:
            await client.close()

    return run(go())


def _turn(text, cid, reply_length=None, kind="voice_turn"):
    body = {"text": text, "client_message_id": cid, "kind": kind}
    if reply_length is not None:
        body["reply_length"] = reply_length
    return body


def test_the_usual_short_limit_does_not_hold_a_turn_that_asked_for_the_full_explanation(adapter):  # noqa: F811
    """The red case first: before T-311, every voice turn carried the one-to-three-sentence note, so asking Otto to
    explain in depth still got a phone-call answer. A turn that asks for depth now carries a note that asks for the
    whole explanation, spoken, and none of the short limit."""
    from cockpit.spoken_style import SPOKEN_STYLE_NOTE

    request = json.loads((FIXTURES / "voice-turn-long-request.json").read_text("utf-8"))
    [(status, _)] = _post(adapter, [request])

    prompt = adapter.received[-1].channel_prompt
    assert status == 202
    assert prompt != SPOKEN_STYLE_NOTE
    assert SHORT_LIMIT not in prompt
    assert "explanation" in prompt and "spoken aloud" in prompt


def test_the_shared_request_fixture_is_what_the_app_sends():
    """The app's HermesBackendTest sends this same body for a turn that asked for depth."""
    check_fixture("voice-turn-long-request.json", _turn("walk me through how the kettle works", "v2", "long"))


def test_the_short_version_and_no_preference_each_get_their_own_note(adapter):  # noqa: F811
    from cockpit.spoken_style import SPOKEN_STYLE_NOTE

    _post(adapter, [_turn("give me the short version", "v1", "short"), _turn("what time is it", "v2")])

    from cockpit.spoken_style import LONG_SPOKEN_NOTE, SHORT_SPOKEN_NOTE

    short, usual = (e.channel_prompt for e in adapter.received[-2:])
    # #44 round 2 (Sonnet F2): the long note also says "in one sentence", so only the note itself tells them apart.
    assert short == SHORT_SPOKEN_NOTE and short != LONG_SPOKEN_NOTE
    assert "explanation" not in short and SHORT_LIMIT not in short
    assert usual == SPOKEN_STYLE_NOTE  # a missing preference keeps the existing behaviour


def test_the_short_note_still_says_what_a_long_task_is_doing_first():
    """#44 round 2 (Opus 6): "briefly, restart the backup" still gets a spoken "starting it now"."""
    from cockpit.spoken_style import LONG_SPOKEN_NOTE, SHORT_SPOKEN_NOTE, SPOKEN_STYLE_NOTE

    line = "When you start a task that takes a while, say briefly what you are doing first."
    assert all(line in note for note in (SPOKEN_STYLE_NOTE, SHORT_SPOKEN_NOTE, LONG_SPOKEN_NOTE))


def test_the_long_note_supersedes_a_profiles_own_short_note_that_comes_after_it(adapter):  # noqa: F811
    """#44 round 2, blocking 1: on a long turn, a profile plugin still appends its short note after his words, later
    in the prompt than ours. The long note must say that note doesn't hold this turn, naming each limit it sets: the
    sentence count and the offer to post the rest in text. Whether a model obeys it is shown only by a real call."""
    from cockpit.spoken_style import LONG_OVERRIDE

    _post(adapter, [_turn("walk me through how the backup works", "v1", "long"), _turn("and is it on now", "v2")])
    long_prompt, usual_prompt = (e.channel_prompt for e in adapter.received[-2:])

    # Where each lands, as Hermes Agent builds the request: ours in the system prompt, the profile's after his words.
    request = [
        {"role": "system", "content": long_prompt},
        {"role": "user", "content": "walk me through how the backup works\n\n" + PROFILE_SHORT_NOTE},
    ]
    system, user = request[0]["content"], request[1]["content"]
    assert SHORT_LIMIT in user and SHORT_LIMIT not in system
    assert LONG_OVERRIDE in system
    override = LONG_OVERRIDE.lower()
    assert "ignore any instruction" in override and "wherever it appears" in override
    assert "a few sentences" in override  # covers "one to three short sentences"
    assert "offer the rest in text" in override  # covers "offer to post it in text"
    # Only the long turn overrides: the usual note leaves a profile's short note standing.
    assert LONG_OVERRIDE not in usual_prompt


def test_a_long_turn_changes_only_itself(adapter):  # noqa: F811
    """Nothing lasting: the next turn, with no preference, is back to the usual short note."""
    from cockpit.spoken_style import SPOKEN_STYLE_NOTE

    _post(adapter, [_turn("explain it in detail", "v1", "long"), _turn("and is it on now", "v2")])

    first, second = (e.channel_prompt for e in adapter.received[-2:])
    assert SHORT_LIMIT not in first
    assert second == SPOKEN_STYLE_NOTE


def test_a_retried_long_turn_reaches_the_bot_once_with_its_length(adapter):  # noqa: F811
    request = _turn("walk me through it", "v1", "long")
    (first_status, first), (second_status, second) = _post(adapter, [request, request])

    assert (first_status, second_status) == (202, 202)
    assert second.get("duplicate") is True and "duplicate" not in first
    assert [e.message_id for e in adapter.received] == ["v1"]  # the gateway ran it once
    assert SHORT_LIMIT not in adapter.received[0].channel_prompt


def test_typed_text_never_takes_a_spoken_length_and_keeps_its_own_style(adapter):  # noqa: F811
    from cockpit.spoken_style import SPOKEN_STYLE_NOTE

    results = _post(adapter, [
        _turn("explain it", "c1", "long", kind="text"),  # refused: a typed message has no spoken style
        {"text": "explain it", "client_message_id": "c2"},
        _turn("and in one line?", "vm1", kind="voice_message"),
    ])

    assert results[0][0] == 400 and results[0][1]["error"]["code"] == "bad_request"
    assert [r[0] for r in results[1:]] == [202, 202]
    typed, voice = adapter.received[-2:]
    assert typed.message_id == "c2" and typed.channel_prompt is None
    assert voice.message_id == "vm1" and voice.channel_prompt == SPOKEN_STYLE_NOTE


def test_an_unknown_length_is_refused(adapter):  # noqa: F811
    [(status, body)] = _post(adapter, [_turn("explain", "v1", "medium")])
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert adapter.received == []
