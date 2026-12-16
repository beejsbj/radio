"""The feedback intake (T-214): the after-call tap, the spoken marker and turn timings reach bjslab,
and no audio is ever stored.

No Hermes Agent needed: the intake runs on the contract's HTTP surface over a scripted bridge, and
its store is a throwaway folder. The request bodies are recorded as contract fixtures, and the app's
tests check that it sends exactly these.
"""

from __future__ import annotations

import json
import logging
import os
import stat
import subprocess
import sys
from pathlib import Path

import pytest
from aiohttp import FormData
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract, feedback
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import create_app

from .conftest import FIXED_EPOCH, REPO_ROOT, check_fixture, fixed_clock, run

BOTS = [contract.bot("otto", "Otto", is_default=True), contract.bot("rose", "Rose")]

# Words no log may ever carry.
SECRET_WORDS = "the locker code is 7 3 9 1 zebra"

SETTINGS = {"hands_free": True, "end_of_turn": "turn_model", "pause_ms": 1200, "turn_model_max_pause_ms": 3000,
            "hold_on_max_ms": 30000, "voice_engine": "kokoro"}

# What the app sends: the contract fixtures pin these exact bodies.
TAP = {"kind": "tap", "record_id": "fb_tap_0001", "call_id": "c_0a1b2c3d4e5f", "bot": "otto",
       "at": "2026-12-13T21:04:05.000Z", "felt": "off", "settings": SETTINGS}
# As a T-214 app sends them (contract/fixtures/v0/*-t214.json): still taken as they are (T-310).
MARKER_T214 = {"kind": "marker", "record_id": "fb_mark_0001", "call_id": "c_0a1b2c3d4e5f", "bot": "otto",
               "at": "2026-12-13T21:03:10.000Z", "at_ms": 51750, "settings": SETTINGS,
               "transcript": [
                   {"at_ms": 41900, "speaker": "burooj", "bot": None, "text": "what's the weather"},
                   {"at_ms": 42920, "speaker": "bot", "bot": "otto", "text": "It's sunny all day."},
                   {"at_ms": 51750, "speaker": "burooj", "bot": None, "text": "and remind me " + SECRET_WORDS},
               ]}
TIMINGS_T214 = {"kind": "timings", "record_id": "fb_time_0001", "call_id": "c_0a1b2c3d4e5f", "bot": "rose",
                "at": "2026-12-13T21:04:00.000Z", "settings": SETTINGS,
                "turns": [
               {"turn_id": "c_0a1b2c3d4e5f-turn-1", "bot": "otto", "speech_ended_at_ms": 2000, "turn_ended_at_ms": 2550,
                "sent_at_ms": 2550, "first_audio_at_ms": 4070, "end_of_turn_ms": 550, "first_audio_ms": 2070,
                "outcome": "spoken"},
               {"turn_id": "c_0a1b2c3d4e5f-turn-2", "bot": "rose", "speech_ended_at_ms": 9200, "turn_ended_at_ms": 9750,
                "sent_at_ms": 10150, "first_audio_at_ms": None, "end_of_turn_ms": 550, "first_audio_ms": None,
                "outcome": "no_answer"},
           ]}

# As the app sends them since T-310: a marker says which turn, and a turn what Burooj heard while he
# waited. TIMINGS is one call through the app's real engine (CallFeedbackTest, the delayed reply): a
# cue, spoken progress, a 6 s wait for the answer and a 1.5 s stall; then a turn the bot never answered.
MARKER = {**MARKER_T214, "turn_id": "c_0a1b2c3d4e5f-turn-4", "during": "waiting", "mode": "direct",
          "route": "bluetooth", "locked": True}
TIMINGS = {"kind": "timings", "record_id": "fb_time_0001", "call_id": "c_0a1b2c3d4e5f", "bot": "otto",
           "at": "2026-12-13T21:04:00.250Z", "settings": SETTINGS,
           "turns": [
               {"turn_id": "c_0a1b2c3d4e5f-turn-1", "bot": "otto", "speech_ended_at_ms": 2000, "turn_ended_at_ms": 2550,
                "sent_at_ms": 2550, "first_audio_at_ms": 8870, "end_of_turn_ms": 550, "first_audio_ms": 6870,
                "outcome": "spoken", "bot_started_at_ms": 2630, "bot_done_at_ms": 8570, "speak_at_ms": 8570,
                "wait_from": "speech_end",
                "cues": [{"cue": "heard_you", "asked_at_ms": 2550, "sounded_at_ms": 2590},
                         {"cue": "working", "asked_at_ms": 4000, "sounded_at_ms": 4040},
                         {"cue": "done", "asked_at_ms": 8570, "sounded_at_ms": 8610}],
                "playback_ended_at_ms": 13870, "playback_end": "finished", "stalls": 1, "stall_ms": 1500,
                "route": "bluetooth", "locked": True, "missing": {}},
               {"turn_id": "c_0a1b2c3d4e5f-turn-2", "bot": "otto", "speech_ended_at_ms": 16000, "turn_ended_at_ms": 16550,
                "sent_at_ms": 16550, "first_audio_at_ms": None, "end_of_turn_ms": 550, "first_audio_ms": None,
                "outcome": "no_answer", "bot_started_at_ms": 16630, "bot_done_at_ms": 19630, "speak_at_ms": None,
                "wait_from": None, "cues": [{"cue": "heard_you", "asked_at_ms": 16550, "sounded_at_ms": 16590}],
                "playback_ended_at_ms": None, "playback_end": None, "stalls": None, "stall_ms": None,
                "route": "bluetooth", "locked": True,
                "missing": {"speak": "no_answer", "answer": "no_answer", "playback_end": "no_answer", "stalls": "no_answer"}},
           ]}


class Bridge:
    async def list_bots(self):
        return BOTS


class Clock:
    def __init__(self, now: float = 1_797_800_000.0):  # 2026-12-20
        self.now = now

    def __call__(self) -> float:
        return self.now


def _setup(tmp_path: Path, *, store: bool = True, clock: Clock | None = None):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    feedback_store = feedback.FeedbackStore(tmp_path / "feedback", clock=clock or Clock()) if store else None

    def app():
        # A new application per request: each test request runs in its own event loop.
        return create_app(Bridge(), keys, hub, feedback=feedback_store)
    return app, key, feedback_store


def auth(key):
    return {"Authorization": f"Bearer {key}"}


async def _post(app, key, *, body=None, data=None, headers=None):
    client = TestClient(TestServer(app()))
    await client.start_server()
    try:
        merged = {**(auth(key) if key else {}), **(headers or {})}
        resp = await client.post("/cockpit/v0/feedback", json=body, data=data, headers=merged)
        return resp.status, await resp.json()
    finally:
        await client.close()


def _files(root: Path) -> list[Path]:
    return sorted(p for p in root.rglob("*") if p.is_file()) if root.exists() else []


# Criterion 1: the after-call tap reaches bjslab, with the call's settings.


def test_the_after_call_tap_is_stored_with_the_calls_settings(tmp_path):
    check_fixture("feedback-tap.json", TAP)
    app, key, store = _setup(tmp_path)

    status, body = run(_post(app, key, body=TAP))

    assert status == 201
    check_fixture("feedback-stored.json", body)
    [stored] = _files(store.root)
    record = json.loads(stored.read_text("utf-8"))
    assert record["felt"] == "off"
    assert record["settings"] == SETTINGS
    assert record["call_id"] == TAP["call_id"] and record["bot"] == "otto"
    assert record["device"] == "radio-test"
    assert record["received_at"].endswith("Z")


def test_records_are_private_files_in_private_folders(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER))

    [stored] = _files(store.root)
    assert stat.S_IMODE(stored.stat().st_mode) == 0o600
    assert stat.S_IMODE(stored.parent.stat().st_mode) == 0o700
    assert stat.S_IMODE(store.root.stat().st_mode) == 0o700


# Criterion 2: the marker, with its settings and the last 30 seconds of transcript.


def test_the_spoken_marker_is_stored_with_its_settings_and_transcript_and_never_logged(tmp_path, caplog):
    check_fixture("feedback-marker.json", MARKER)
    app, key, store = _setup(tmp_path)
    caplog.set_level(logging.DEBUG)

    status, body = run(_post(app, key, body=MARKER))

    assert status == 201 and body["kind"] == "marker"
    [stored] = _files(store.root)
    record = json.loads(stored.read_text("utf-8"))
    assert record["at_ms"] == 51750
    assert record["settings"] == SETTINGS
    assert [line["text"] for line in record["transcript"]] == [line["text"] for line in MARKER["transcript"]]
    assert SECRET_WORDS not in caplog.text, "Burooj's words reached a log"
    assert "stored a marker feedback record" in caplog.text


# Criterion 3: timings.


def test_a_calls_timings_are_stored(tmp_path):
    # The engine's timing record includes the call's barge-in and admission choices.
    settings = {**SETTINGS, "barge_in": "duck_then_judge", "admission": "isolated", "without_judge": "open"}
    check_fixture("feedback-timings.json", {**TIMINGS, "settings": settings})
    app, key, store = _setup(tmp_path)

    status, _body = run(_post(app, key, body=TIMINGS))

    assert status == 201
    [stored] = _files(store.root)
    turns = json.loads(stored.read_text("utf-8"))["turns"]
    assert [(t["end_of_turn_ms"], t["first_audio_ms"], t["outcome"]) for t in turns] == [
        (550, 6870, "spoken"), (550, None, "no_answer")]
    # T-310: what Burooj heard while he waited is kept as sent, a missing value with its cause.
    assert turns[0]["cues"] == TIMINGS["turns"][0]["cues"]
    assert (turns[0]["stalls"], turns[0]["stall_ms"], turns[0]["playback_end"]) == (1, 1500, "finished")
    assert turns[1]["first_audio_at_ms"] is None and turns[1]["missing"]["answer"] == "no_answer"
    assert turns[1]["stalls"] is None, "a missing stall count is stored as missing, never as 0"


def test_a_marker_says_which_turn_and_moment_it_is_about(tmp_path):
    app, key, store = _setup(tmp_path)

    status, _body = run(_post(app, key, body=MARKER))

    assert status == 201
    [stored] = _files(store.root)
    record = json.loads(stored.read_text("utf-8"))
    assert {k: record[k] for k in ("turn_id", "during", "mode", "route", "locked")} == {
        "turn_id": "c_0a1b2c3d4e5f-turn-4", "during": "waiting", "mode": "direct", "route": "bluetooth", "locked": True}


@pytest.mark.parametrize("fixture, body", [("feedback-timings-t214.json", TIMINGS_T214),
                                           ("feedback-marker-t214.json", MARKER_T214)])
def test_a_record_from_a_t214_app_is_still_taken_and_given_nothing_it_did_not_say(tmp_path, fixture, body):
    check_fixture(fixture, body)
    app, key, store = _setup(tmp_path)

    status, _body = run(_post(app, key, body=body))

    assert status == 201
    [stored] = _files(store.root)
    record = json.loads(stored.read_text("utf-8"))
    added = set(record) - set(body) - {"contract", "device", "received_at"}
    assert not added, f"the intake invented {added}"
    for turn, sent in zip(record.get("turns", []), body.get("turns", [])):
        assert set(turn) == set(sent), "a T-214 turn was given fields it never had"


@pytest.mark.parametrize("change", [
    {"wait_from": "the_cue"},
    {"playback_end": "paused"},
    {"stalls": -1},
    {"stalls": True},
    {"stall_ms": "1500"},
    {"locked": "yes"},
    {"route": "Bluetooth Headset"},
    # T-351: `$` also matches before a final newline; a name with one would be stored and grouped apart.
    {"route": "bluetooth\n"},
    {"cues": [{"cue": "working\n", "asked_at_ms": 2550, "sounded_at_ms": 2590}]},
    {"missing": {"answer": "fast"}},
    {"missing": {"lunch": "no_answer"}},
    {"cues": [{"cue": "heard_you", "asked_at_ms": 2550, "sounded_at_ms": 2590, "volume": 3}]},
    {"cues": [{"cue": "Heard you.", "asked_at_ms": 2550, "sounded_at_ms": 2590}]},
    {"cues": [{"asked_at_ms": 2550, "sounded_at_ms": 2590}]},
    {"cues": "heard_you"},
    {"surprise": 1},
])
def test_a_turn_with_a_bad_t310_field_is_refused(tmp_path, change):
    app, key, store = _setup(tmp_path)
    body = json.loads(json.dumps(TIMINGS))
    body["turns"][0].update(change)

    status, answer = run(_post(app, key, body=body))

    assert (status, answer["error"]["code"]) == (400, "bad_request")
    assert _files(store.root) == []


@pytest.mark.parametrize("change", [{"during": "napping"}, {"mode": "duplex"}, {"turn_id": "no spaces allowed"},
                                    {"route": "speaker\n"}])
def test_a_marker_with_a_bad_moment_is_refused(tmp_path, change):
    app, key, store = _setup(tmp_path)

    status, answer = run(_post(app, key, body={**MARKER, **change}))

    assert (status, answer["error"]["code"]) == (400, "bad_request")


# T-365: `$` also matches before a final newline, so `.match` let these through. record_id becomes the stored file's
# name; the others would be stored and grouped apart from the same value without it.
@pytest.mark.parametrize("body", [
    {**TAP, "record_id": "fb_tap_0001\n"},
    {**TAP, "call_id": "c_0a1b2c3d4e5f\n"},
    {**TAP, "bot": "otto\n"},
    {**TAP, "settings": {**SETTINGS, "hands_free_x\n": True}},
    {**MARKER, "turn_id": "c_0a1b2c3d4e5f-turn-4\n"},
    {**TIMINGS, "turns": [{**TIMINGS["turns"][0], "turn_id": "c_0a1b2c3d4e5f-turn-1\n"}]},
    {**TIMINGS, "turns": [{**TIMINGS["turns"][0], "bot": "otto\n"}]},
], ids=["record_id", "call_id", "bot", "settings key", "marker turn_id", "turn's turn_id", "turn's bot"])
def test_an_id_or_name_with_a_trailing_newline_is_refused(tmp_path, body):
    app, key, store = _setup(tmp_path)

    status, answer = run(_post(app, key, body=body))

    assert (status, answer["error"]["code"]) == (400, "bad_request")
    assert _files(store.root) == []


def test_sending_a_record_again_stores_it_once(tmp_path):
    app, key, store = _setup(tmp_path)

    first = run(_post(app, key, body=TAP))
    second = run(_post(app, key, body=TAP))

    assert first[0] == 201 and not first[1]["duplicate"]
    assert second[0] == 200 and second[1]["duplicate"]
    assert len(_files(store.root)) == 1


# Criterion 4: no audio is stored.


@pytest.mark.parametrize("content_type", ["audio/wav", "audio/ogg; codecs=opus", "audio/webm", "video/mp4",
                                          "application/octet-stream", "application/ogg"])
def test_an_audio_body_is_refused_and_nothing_is_stored(tmp_path, content_type):
    app, key, store = _setup(tmp_path)

    status, body = run(_post(app, key, data=b"RIFF\x24\x00\x00\x00WAVEfmt " + bytes(64),
                             headers={"Content-Type": content_type}))

    assert status == 415
    assert body["error"]["code"] == "audio_refused"
    assert _files(store.root) == []


def test_a_multipart_upload_is_refused_as_audio(tmp_path):
    app, key, store = _setup(tmp_path)
    form = FormData()
    form.add_field("record", json.dumps(TAP), content_type="application/json")
    form.add_field("audio", b"RIFF\x00\x00\x00\x00WAVE", filename="moment.wav", content_type="audio/wav")

    status, body = run(_post(app, key, data=form))

    assert status == 415 and body["error"]["code"] == "audio_refused"
    assert _files(store.root) == []


@pytest.mark.parametrize("smuggled", [
    {**MARKER, "audio": "UklGRiQAAABXQVZFZm10IBAAAAABAAEA"},
    {**MARKER, "settings": {**SETTINGS, "recording_b64": "UklGRiQ"}},
    {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "UklGR" + "A" * 400}]},
    {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "data:audio/wav;base64,UklGR"}]},
    {**TAP, "note": "data:audio/ogg;base64,T2dnUw"},
])
def test_json_that_carries_audio_is_refused_and_nothing_is_stored(tmp_path, smuggled):
    app, key, store = _setup(tmp_path)

    status, body = run(_post(app, key, body=smuggled))

    assert status == 415
    assert body["error"]["code"] == "audio_refused"
    assert "UklGR" not in body["error"]["message"], "the refusal echoes the value"
    assert _files(store.root) == []


def test_the_refusal_is_the_contracts(tmp_path):
    app, key, _store = _setup(tmp_path)
    status, body = run(_post(app, key, data=b"\x00" * 32, headers={"Content-Type": "audio/wav"}))
    assert status == 415
    check_fixture("feedback-audio-refused.json", body)


def test_a_find_for_audio_in_the_intakes_store_finds_none(tmp_path):
    """After every kind of record, and every kind of refused audio, the store holds only JSON records."""
    app, key, store = _setup(tmp_path)
    for body in (TAP, MARKER, TIMINGS):
        assert run(_post(app, key, body=body))[0] == 201
    assert run(_post(app, key, data=b"RIFF....WAVE", headers={"Content-Type": "audio/wav"}))[0] == 415
    assert run(_post(app, key, body={**MARKER, "record_id": "fb_mark_0002", "audio": "UklGR"}))[0] == 415

    found = subprocess.run([str(REPO_ROOT / "plugin" / "proof" / "feedback-no-audio.sh"), str(store.root)],
                           capture_output=True, text=True)

    assert found.returncode == 0, found.stdout + found.stderr
    assert found.stdout.strip().endswith("no audio")
    assert "3 record file(s)" in found.stdout
    assert SECRET_WORDS not in found.stdout


def test_the_find_notices_an_audio_file(tmp_path):
    """The proof script is not blind: a WAV dropped into the store is reported."""
    root = tmp_path / "feedback" / "2026-12-13"
    root.mkdir(parents=True)
    (root / "moment.wav").write_bytes(b"RIFF....WAVE")

    found = subprocess.run([str(REPO_ROOT / "plugin" / "proof" / "feedback-no-audio.sh"), str(tmp_path / "feedback")],
                           capture_output=True, text=True)

    assert found.returncode == 1
    assert "moment.wav" in found.stdout


# The route's edges.


def test_the_intake_needs_the_device_key(tmp_path):
    app, _key, store = _setup(tmp_path)
    for key in (None, "cpr_wrong"):
        status, body = run(_post(app, key, body=TAP))
        assert status == 401 and body["error"]["code"] == "unauthorized"
    assert _files(store.root) == []


@pytest.mark.parametrize("bad", [
    {**TAP, "kind": "vibe"},
    {**TAP, "felt": "meh"},
    {**TAP, "record_id": "x"},
    {**TAP, "mood": "fine"},
    {k: v for k, v in TAP.items() if k != "settings"},
    {**TAP, "settings": {"hands_free": {"nested": True}}},
    {**MARKER, "transcript": [{"at_ms": 1, "speaker": "someone", "bot": None, "text": "hi"}]},
    {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "hi", "extra": 1}]},
    {**TIMINGS, "turns": [{**TIMINGS["turns"][0], "outcome": "great"}]},
    {**TIMINGS, "turns": [{**TIMINGS["turns"][0], "sent_at_ms": -5}]},
    [TAP],
])
def test_records_outside_the_contract_are_refused(tmp_path, bad):
    app, key, store = _setup(tmp_path)

    status, body = run(_post(app, key, body=bad))

    assert status == 400 and body["error"]["code"] == "bad_request"
    assert _files(store.root) == []


def test_a_body_over_the_limit_is_refused(tmp_path):
    app, key, store = _setup(tmp_path)
    huge = {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "word " * 399}] * 60}

    status, body = run(_post(app, key, body=huge))

    assert status == 413 and body["error"]["code"] == "too_long"
    assert _files(store.root) == []


def test_a_settings_switch_a_later_ticket_adds_needs_no_plugin_change(tmp_path):
    app, key, store = _setup(tmp_path)
    later = {**TAP, "settings": {**SETTINGS, "gate": "conversation", "mode": "auto", "barge_in": "duck_then_judge"}}

    status, _body = run(_post(app, key, body=later))

    assert status == 201
    assert json.loads(_files(store.root)[0].read_text("utf-8"))["settings"]["gate"] == "conversation"


def test_a_backend_that_keeps_no_feedback_says_so(tmp_path):
    app, key, _store = _setup(tmp_path, store=False)
    status, body = run(_post(app, key, body=TAP))
    assert status == 404 and body["error"]["code"] == "not_found"


# Retention.


def test_records_past_the_retention_limit_are_deleted(tmp_path):
    clock = Clock()
    store = feedback.FeedbackStore(tmp_path / "feedback", retention_days=30, clock=clock)
    store.save(feedback.validate(TAP), "radio-test")
    clock.now += 31 * 24 * 3600

    store.save(feedback.validate(MARKER), "radio-test")

    remaining = [json.loads(p.read_text("utf-8"))["kind"] for p in _files(store.root)]
    assert remaining == ["marker"], "the 31-day-old tap was kept"


def test_records_inside_the_retention_limit_are_kept(tmp_path):
    clock = Clock()
    store = feedback.FeedbackStore(tmp_path / "feedback", retention_days=30, clock=clock)
    store.save(feedback.validate(TAP), "radio-test")
    clock.now += 29 * 24 * 3600

    store.save(feedback.validate(MARKER), "radio-test")

    assert len(_files(store.root)) == 2


def test_the_store_prunes_when_it_opens(tmp_path):
    clock = Clock()
    feedback.FeedbackStore(tmp_path / "feedback", clock=clock).save(feedback.validate(TAP), "radio-test")
    clock.now += 40 * 24 * 3600

    feedback.FeedbackStore(tmp_path / "feedback", clock=clock)

    assert _files(tmp_path / "feedback") == []


@pytest.mark.parametrize("raw, days, problems", [
    (None, 30, 0), (7, 7, 0), (0, 30, 1), (400, 30, 1), ("30", 30, 1), (True, 30, 1)])
def test_the_retention_setting(raw, days, problems):
    got, found = feedback.retention_from_config(raw)
    assert (got, len(found)) == (days, problems)


# The grouping report (docs/feedback-grouping.md).


def _report(store_root: Path, *args: str) -> subprocess.CompletedProcess:
    return subprocess.run([sys.executable, "-I", str(REPO_ROOT / "plugin" / "feedback-report.py"), "--store", str(store_root), *args],
                          capture_output=True, text=True)


def test_the_grouping_report_groups_by_arrangement_and_keeps_words_out_unless_asked(tmp_path):
    app, key, store = _setup(tmp_path)
    for body in (TAP, MARKER, TIMINGS,
                 {**TAP, "record_id": "fb_tap_0002", "call_id": "c_other", "felt": "good",
                  "settings": {**SETTINGS, "voice_engine": "supertonic"}}):
        assert run(_post(app, key, body=body))[0] == 201

    plain = _report(store.root)
    shown = _report(store.root, "--show-transcripts")
    as_json = json.loads(_report(store.root, "--json").stdout)

    assert plain.returncode == 0, plain.stderr
    assert SECRET_WORDS not in plain.stdout, "the report printed Burooj's words without being asked"
    assert "fb_mark_0001" in plain.stdout
    assert SECRET_WORDS in shown.stdout
    kokoro = next(g for g in as_json if "voice_engine=kokoro" in g["arrangement"])
    supertonic = next(g for g in as_json if "voice_engine=supertonic" in g["arrangement"])
    assert (kokoro["calls"], kokoro["felt_off"], kokoro["markers"]) == (1, 1, 1)
    assert kokoro["end_of_turn_ms"] == {"n": 2, "median": 550, "p90": 550, "worst": 550}
    # T-310: the wait from the last word, not a first audio that may count from the turn's end.
    assert kokoro["wait_ms"] == {"n": 1, "median": 6870, "p90": 6870, "worst": 6870}
    assert (supertonic["calls"], supertonic["felt_good"]) == (1, 1)


# Round 2 (PR #29 review).


@pytest.mark.parametrize("words", [
    "the metadata: field was wrong",
    "Data: it said the data: was fine",
    "send the data: now, please",
    "metadata:,something",
])
def test_prose_with_data_colon_is_words_and_is_stored(tmp_path, words):
    app, key, store = _setup(tmp_path)
    marker = {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": words}]}

    status, _body = run(_post(app, key, body=marker))

    assert status == 201, "the flagged moment was refused as audio"
    assert json.loads(_files(store.root)[0].read_text("utf-8"))["transcript"][0]["text"] == words


@pytest.mark.parametrize("uri", [
    "data:audio/wav;base64,UklGR",
    "here it is data:audio/ogg;base64,T2dnUw",
    "DATA:application/octet-stream,AAAA",
    "data:;base64,UklGR",
    "data:,raw",
])
def test_a_data_uri_is_still_refused_as_audio(tmp_path, uri):
    app, key, store = _setup(tmp_path)

    status, body = run(_post(app, key, body={**TAP, "note": uri}))

    assert status == 415 and body["error"]["code"] == "audio_refused"
    assert _files(store.root) == []


def _with_pause(literal: str) -> bytes:
    return json.dumps(TAP).replace('"pause_ms": 1200', f'"pause_ms": {literal}').encode()


async def _post_raw(app, key, raw: bytes):
    client = TestClient(TestServer(app()))
    await client.start_server()
    try:
        resp = await client.post("/cockpit/v0/feedback", data=raw,
                                 headers={**auth(key), "Content-Type": "application/json"})
        return resp.status, await resp.json()
    finally:
        await client.close()


@pytest.mark.parametrize("raw", [
    b"[" * 30_000 + b"]" * 30_000,                                           # RecursionError
    json.dumps(TAP)[:-1].encode() + b', "x": ' + b"9" * 5_000 + b"}",        # int past the digit limit
    _with_pause("NaN"),
    _with_pause("Infinity"),
    _with_pause("-Infinity"),
    _with_pause("1e999"),
])
def test_json_that_cant_be_read_safely_is_a_bad_request_not_a_crash(tmp_path, raw):
    app, key, store = _setup(tmp_path)
    assert len(raw) <= feedback.MAX_BODY_BYTES

    status, body = run(_post_raw(app, key, raw))

    assert status == 400 and body["error"]["code"] == "bad_request"
    assert _files(store.root) == []


def test_the_timing_exemption_holds_only_inside_turns(tmp_path):
    app, key, store = _setup(tmp_path)
    sneaky = {**TAP, "settings": {**SETTINGS, "first_audio_ms": 5}}

    status, body = run(_post(app, key, body=sneaky))

    assert status == 415 and body["error"]["code"] == "audio_refused"
    assert _files(store.root) == []


def test_prune_leaves_symlinks_and_other_names_alone(tmp_path):
    clock = Clock()
    outside = tmp_path / "outside"
    outside.mkdir()
    (outside / "keep.json").write_text("{}")
    root = tmp_path / "feedback"
    root.mkdir()
    (root / "2001-01-01").symlink_to(outside, target_is_directory=True)
    (root / "notes").mkdir()
    (root / "notes" / "x.json").write_text("{}")
    (root / "2001-01-02.txt").write_text("x")

    removed = feedback.FeedbackStore(root, clock=clock).prune()

    assert removed == 0
    assert (root / "2001-01-01").is_symlink() and (outside / "keep.json").exists()
    assert (root / "notes" / "x.json").exists() and (root / "2001-01-02.txt").exists()


def _open_fds() -> int:
    return len(os.listdir("/dev/fd"))


def test_a_failed_write_leaks_no_file_descriptor(tmp_path, monkeypatch):
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=Clock())
    record = feedback.validate(TAP)

    def broken(_fd, _mode):
        raise OSError(5, "I/O error")
    monkeypatch.setattr(feedback.os, "fchmod", broken)
    before = _open_fds()
    for _ in range(5):
        with pytest.raises(OSError):
            store.save(record, "radio-test")

    assert _open_fds() == before, "a descriptor leaked"
    assert _files(store.root) == []


def test_past_the_daily_quota_the_intake_says_so_and_stores_nothing(tmp_path, monkeypatch):
    monkeypatch.setattr(feedback, "MAX_RECORDS_PER_DAY", 3)
    app, key, store = _setup(tmp_path)
    for n in range(3):
        status, _ = run(_post(app, key, body={**TAP, "record_id": f"fb_tap_q{n:04d}"}))
        assert status == 201

    status, body = run(_post(app, key, body={**TAP, "record_id": "fb_tap_q0099"}))
    again, _ = run(_post(app, key, body={**TAP, "record_id": "fb_tap_q0000"}))

    assert status == 429 and body["error"]["code"] == "too_many_records"
    assert again == 200, "a duplicate of a stored record still answers as stored"
    assert len(_files(store.root)) == 3


def test_the_quota_is_per_day(tmp_path, monkeypatch):
    monkeypatch.setattr(feedback, "MAX_RECORDS_PER_DAY", 1)
    clock = Clock()
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=clock)
    store.save(feedback.validate(TAP), "radio-test")
    clock.now += 24 * 3600

    store.save(feedback.validate(MARKER), "radio-test")

    assert len(_files(store.root)) == 2
