"""The feedback intake (T-214): the after-call tap, the spoken marker and turn timings reach bjslab,
and no audio is ever stored.

No Hermes Agent needed: the intake runs on the contract's HTTP surface over a scripted bridge, and
its store is a throwaway folder. The request bodies are recorded as contract fixtures, and the app's
tests check that it sends exactly these.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import stat
import subprocess
import sys
import threading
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


# Criterion 2: the marker, with its settings. Since T-394 it never keeps the words an older app sends.


def test_the_spoken_marker_is_stored_with_its_settings_and_none_of_its_words_and_never_logged(tmp_path, caplog):
    check_fixture("feedback-marker.json", MARKER)
    app, key, store = _setup(tmp_path)
    caplog.set_level(logging.DEBUG)

    status, body = run(_post(app, key, body=MARKER))

    assert status == 201 and body["kind"] == "marker"
    [stored] = _files(store.root)
    record = json.loads(stored.read_text("utf-8"))
    assert record["at_ms"] == 51750
    assert record["settings"] == SETTINGS
    assert "transcript" not in record, "the legacy transcript was stored"
    assert SECRET_WORDS not in stored.read_text("utf-8")
    assert SECRET_WORDS not in caplog.text, "Burooj's words reached a log"
    assert "stored a marker feedback record" in caplog.text


# Criterion 3: timings.


def test_a_calls_timings_are_stored(tmp_path):
    # T-310's fixture comes from the real engine, which also sends T-217's barge-in setting.
    check_fixture("feedback-timings.json", {**TIMINGS, "settings": {**SETTINGS, "barge_in": "duck_then_judge"}})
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


def test_recognized_settings_from_other_arrangements_are_accepted(tmp_path):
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


def test_reopen_discards_only_abandoned_words_files_and_never_a_writers_file(tmp_path, monkeypatch):
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=Clock())
    marker, _ = store.save(feedback.validate(MARKER), "radio-test")
    day = marker.parent
    tmp = day / ".fb_mark_0001.words.123.tmp"
    tmp.write_text(SECRET_WORDS)
    other = tmp_path / "other"
    other.mkdir()
    (store.root / "2026-12-19").symlink_to(other, target_is_directory=True)
    (store.root / "2026-12-99").mkdir()
    untouched = [other / tmp.name, store.root / "2026-12-99" / tmp.name, day / ".fb_mark_0001.123.tmp",
                 day / ".fb_mark_0001.words.any.tmp", day / ".short.words.123.tmp"]
    for path in untouched:
        path.write_text("unrelated")
    link = day / ".fb_mark_0001.words.456.tmp"
    link.symlink_to(untouched[0])

    # Make contention deterministic without a timeout. Startup must skip cleanup if it cannot lock.
    with store._locked(), monkeypatch.context() as patch:
        flock = feedback.fcntl.flock
        patch.setattr(feedback.fcntl, "flock", lambda fd, op: flock(fd, op | feedback.fcntl.LOCK_NB))
        feedback.FeedbackStore(store.root, clock=Clock())
        assert tmp.is_file()

    feedback.FeedbackStore(store.root, clock=Clock())
    assert not tmp.exists() and marker.is_file()
    assert link.is_symlink() and all(p.read_text() == "unrelated" for p in untouched)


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
    assert "no words kept" in plain.stdout
    assert SECRET_WORDS not in shown.stdout, "the marker's words were never kept, so not even --show-transcripts has them"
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
    assert words not in _files(store.root)[0].read_text("utf-8"), "words were checked, then must be dropped"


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


# T-394: the intake keeps no words by default, and keeps them for one marker only when Burooj asked for that
# mark. Everything below is synthetic: invented lines, an invented device, a store in tmp_path.

# The marker's moment is at_ms 51750. These lines are what an app would offer after "include what we just
# said": the 30 s before the mark, the mark's own moment included.
WORDS_LINES = [
    {"at_ms": 21750, "speaker": "burooj", "bot": None, "text": "alpha question at the very edge"},
    {"at_ms": 42920, "speaker": "bot", "bot": "otto", "text": "bravo answer " + SECRET_WORDS},
]
WORDS = {"record_id": "fb_mark_0001", "call_id": "c_0a1b2c3d4e5f", "at_ms": 51750, "transcript": WORDS_LINES}
# What a T-394 app sends for the mark itself: metadata only, the old empty array still on the wire.
MARKER_METADATA = {**MARKER, "transcript": []}


def _setup_devices(tmp_path: Path, *, clock: Clock | None = None):
    """As ``_setup``, with a second device: (app, key, other_key, store)."""
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key, other = keys.issue("radio-test"), keys.issue("radio-other")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=clock or Clock())

    def app():
        return create_app(Bridge(), keys, hub, feedback=store)
    return app, key, other, store


async def _post_to(app, key, path, *, body=None, data=None, headers=None):
    client = TestClient(TestServer(app()))
    await client.start_server()
    try:
        merged = {**(auth(key) if key else {}), **(headers or {})}
        resp = await client.post(path, json=body, data=data, headers=merged)
        return resp.status, await resp.json()
    finally:
        await client.close()


def _words(app, key, body=WORDS):
    return run(_post_to(app, key, "/cockpit/v0/feedback/words", body=body))


def _record(store, record_id="fb_mark_0001"):
    path = store.find(record_id)
    return json.loads(path.read_text("utf-8")) if path else None


def _digest(root: Path) -> dict[str, str]:
    return {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in _files(root)}


def test_both_routes_wait_for_storage_off_the_gateway_thread(tmp_path, monkeypatch):
    app, key, store = _setup(tmp_path)
    gateway = threading.get_ident()
    writes = []
    write = store._write

    def observe(path, record):
        assert threading.get_ident() != gateway
        write(path, record)
        writes.append("words" if "transcript" in record else "marker")

    monkeypatch.setattr(store, "_write", observe)
    assert run(_post(app, key, body=MARKER_METADATA))[0] == 201
    assert writes == ["marker"]
    assert _words(app, key)[0] == 201
    assert writes == ["marker", "words"]


# By default: every word is checked, then none is kept.


@pytest.mark.parametrize("body", [
    pytest.param(MARKER, id="t310 marker with a transcript"),
    pytest.param(MARKER_T214, id="t214 marker with a transcript"),
    pytest.param(MARKER_METADATA, id="the old empty transcript array"),
    pytest.param({k: v for k, v in MARKER.items() if k != "transcript"}, id="no transcript at all"),
])
def test_a_marker_is_stored_without_any_words_whatever_an_older_app_sends(tmp_path, body, caplog):
    app, key, store = _setup(tmp_path)
    caplog.set_level(logging.DEBUG)

    status, answer = run(_post(app, key, body=body))

    assert status == 201
    assert answer == {"contract": "v0", "stored": True, "kind": "marker", "record_id": "fb_mark_0001", "duplicate": False, "accepts_words": True}
    [stored] = _files(store.root)
    text = stored.read_text("utf-8")
    assert "transcript" not in json.loads(text)
    for line in MARKER_T214["transcript"]:
        assert line["text"] not in text, "a word of the legacy transcript was stored"
    assert SECRET_WORDS not in caplog.text


def test_a_taps_note_is_checked_and_dropped_too(tmp_path):
    app, key, store = _setup(tmp_path)
    note = "the note says zebra locker"

    status, _answer = run(_post(app, key, body={**TAP, "note": note}))

    assert status == 201
    [stored] = _files(store.root)
    assert "note" not in json.loads(stored.read_text("utf-8")) and note not in stored.read_text("utf-8")
    too_long = {**TAP, "record_id": "fb_tap_0002", "note": "x " * 300}
    assert run(_post(app, key, body=too_long))[0] == 400, "a note is still validated before it is dropped"


@pytest.mark.parametrize("bad", [
    {**MARKER, "transcript": "the whole thing as one string"},
    {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "  "}]},
    {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "x"}] * 61},
])
def test_a_legacy_transcript_that_is_not_valid_is_still_refused(tmp_path, bad):
    app, key, store = _setup(tmp_path)

    status, answer = run(_post(app, key, body=bad))

    assert (status, answer["error"]["code"]) == (400, "bad_request")
    assert _files(store.root) == []


def test_a_legacy_transcript_with_audio_is_still_refused_and_nothing_is_stored(tmp_path):
    app, key, store = _setup(tmp_path)
    smuggled = {**MARKER, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "UklGR" + "A" * 400}]}

    status, answer = run(_post(app, key, body=smuggled))

    assert (status, answer["error"]["code"]) == (415, "audio_refused")
    assert _files(store.root) == []


def test_the_store_itself_drops_words_so_no_caller_can_keep_them_by_mistake(tmp_path):
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=Clock())

    path, duplicate = store.save(feedback.validate(MARKER), "radio-test")

    assert not duplicate
    assert "transcript" not in json.loads(path.read_text("utf-8"))


# The opt-in: POST /feedback/words.


def test_words_are_attached_to_the_stored_marker_in_its_own_file(tmp_path, caplog):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    [before_path] = _files(store.root)
    before = json.loads(before_path.read_text("utf-8"))
    caplog.set_level(logging.DEBUG)

    status, answer = _words(app, key)

    assert status == 201
    assert answer == {"contract": "v0", "stored": True, "kind": "marker", "record_id": "fb_mark_0001",
                      "duplicate": False, "words_attached": True}
    [after_path] = _files(store.root)
    assert after_path == before_path, "the words went to a second file, or moved the marker"
    after = json.loads(after_path.read_text("utf-8"))
    assert after["transcript"] == WORDS_LINES
    assert after["words_received_at"].endswith("Z")
    assert {k: v for k, v in after.items() if k not in ("transcript", "words_received_at")} == before
    assert stat.S_IMODE(after_path.stat().st_mode) == 0o600
    assert SECRET_WORDS not in caplog.text, "Burooj's words reached a log"
    assert "attached words for a marker feedback record" in caplog.text


def test_words_may_arrive_after_a_marker_that_a_legacy_app_sent_with_its_transcript(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER))

    status, _answer = _words(app, key)

    assert status == 201
    assert _record(store)["transcript"] == WORDS_LINES, "only the lines Burooj allowed are kept"


def test_the_words_boundaries_are_the_30_seconds_before_the_mark_and_the_mark_itself(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    edge = {"at_ms": 51750 - 30_000, "speaker": "burooj", "bot": None, "text": "first moment of the window"}
    mark = {"at_ms": 51750, "speaker": "bot", "bot": "otto", "text": "the moment itself"}

    status, _answer = _words(app, key, {**WORDS, "transcript": [edge, mark]})

    assert status == 201


@pytest.mark.parametrize("line, why", [
    ({"at_ms": 51750 - 30_001, "speaker": "burooj", "bot": None, "text": "a millisecond too early"}, "before the window"),
    ({"at_ms": 51751, "speaker": "burooj", "bot": None, "text": "said after the mark"}, "after the mark"),
    ({"at_ms": 5, "speaker": "bot", "bot": "otto", "text": "a reply that began long before"}, "long before"),
])
def test_a_line_outside_the_window_refuses_the_whole_request_and_attaches_nothing(tmp_path, line, why):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    before = _digest(store.root)

    status, answer = _words(app, key, {**WORDS, "transcript": [WORDS_LINES[1], line]})

    assert (status, answer["error"]["code"]) == (400, "bad_request"), why
    assert line["text"] not in json.dumps(answer), "the refusal echoes a word"
    assert _digest(store.root) == before


@pytest.mark.parametrize("change, status, code", [
    ({"transcript": []}, 400, "bad_request"),
    ({"transcript": "words"}, 400, "bad_request"),
    ({"transcript": [{"at_ms": 50000, "speaker": "burooj", "bot": None, "text": "   "}]}, 400, "bad_request"),
    ({"transcript": [{"at_ms": 50000, "speaker": "someone", "bot": None, "text": "hi"}]}, 400, "bad_request"),
    ({"transcript": [{"speaker": "burooj", "bot": None, "text": "no moment"}]}, 400, "bad_request"),
    ({"transcript": [{"at_ms": 50000, "speaker": "burooj", "bot": None, "text": "UklGR" + "A" * 400}]}, 415, "audio_refused"),
    ({"transcript": [{"at_ms": 50000, "speaker": "burooj", "bot": None, "text": "data:audio/wav;base64,UklGR"}]}, 415,
     "audio_refused"),
    ({"audio": "UklGR"}, 415, "audio_refused"),
    ({"kind": "marker"}, 400, "bad_request"),
    ({"settings": SETTINGS}, 400, "bad_request"),
    ({"record_id": "x"}, 400, "bad_request"),
    ({"record_id": "fb_mark_0001\n"}, 400, "bad_request"),
    ({"call_id": 7}, 400, "bad_request"),
    ({"at_ms": -1}, 400, "bad_request"),
    ({"at_ms": "51750"}, 400, "bad_request"),
])
def test_a_bad_words_request_is_refused_and_attaches_nothing(tmp_path, change, status, code):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    before = _digest(store.root)

    got, answer = _words(app, key, {**WORDS, **change})

    assert (got, answer["error"]["code"]) == (status, code)
    assert _digest(store.root) == before


def test_a_words_request_that_is_not_an_object_or_not_json_is_a_bad_request(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))

    for body in ([WORDS], "words"):
        assert _words(app, key, body)[0] == 400
    status, answer = run(_post_to(app, key, "/cockpit/v0/feedback/words", data=b"{nope", headers={"Content-Type": "application/json"}))
    assert (status, answer["error"]["code"]) == (400, "bad_request")
    status, _answer = run(_post_to(app, key, "/cockpit/v0/feedback/words", data=b"RIFF", headers={"Content-Type": "audio/wav"}))
    assert status == 415
    assert "transcript" not in _record(store)


def test_a_words_body_over_the_limit_is_refused(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    line = {"at_ms": 50000, "speaker": "burooj", "bot": None, "text": "word " * 399}

    status, answer = _words(app, key, {**WORDS, "transcript": [line] * 60})

    assert (status, answer["error"]["code"]) == (413, "too_long")
    assert "transcript" not in _record(store)


def test_words_need_the_device_key(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))

    for bad in (None, "cpr_wrong"):
        status, answer = _words(app, bad)
        assert (status, answer["error"]["code"]) == (401, "unauthorized")
    assert "transcript" not in _record(store)


def test_a_backend_that_keeps_no_feedback_takes_no_words(tmp_path):
    app, key, _store = _setup(tmp_path, store=False)

    status, answer = _words(app, key)

    assert (status, answer["error"]["code"]) == (404, "not_found")


# Retries, lost acknowledgements, restarts.


def test_the_same_words_again_are_a_duplicate_and_change_nothing(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    assert _words(app, key)[0] == 201
    before = _digest(store.root)

    status, answer = _words(app, key)

    assert status == 200
    assert answer == {"contract": "v0", "stored": True, "kind": "marker", "record_id": "fb_mark_0001",
                      "duplicate": True, "words_attached": True}
    assert _digest(store.root) == before, "a retry rewrote the record"


def test_a_late_copy_of_the_base_mark_never_erases_the_words(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    _words(app, key)
    before = _digest(store.root)

    for base in (MARKER_METADATA, MARKER):
        status, answer = run(_post(app, key, body=base))
        assert (status, answer["duplicate"]) == (200, True)

    assert _digest(store.root) == before
    assert _record(store)["transcript"] == WORDS_LINES


def test_words_whose_acknowledgement_was_lost_and_a_restart_in_between_attach_once(tmp_path):
    clock = Clock()
    app, key, store = _setup(tmp_path, clock=clock)
    run(_post(app, key, body=MARKER_METADATA))
    assert _words(app, key)[0] == 201  # the phone never heard this answer
    before = _digest(store.root)

    # The gateway restarts: a new store over the same folder, a new application.
    reopened = feedback.FeedbackStore(tmp_path / "feedback", clock=clock)
    keys = DeviceKeyStore(tmp_path / "devices.json")
    app2 = lambda: create_app(Bridge(), keys, EventHub(clock=fixed_clock, epoch=FIXED_EPOCH), feedback=reopened)  # noqa: E731

    base_status, base = run(_post(app2, key, body=MARKER_METADATA))
    words_status, words = _words(app2, key)

    assert (base_status, base["duplicate"]) == (200, True)
    assert (words_status, words["duplicate"], words["words_attached"]) == (200, True, True)
    assert _digest(reopened.root) == before
    assert len(_files(reopened.root)) == 1


def test_words_that_reach_the_gateway_before_the_mark_are_refused_so_the_phone_sends_the_mark_first(tmp_path):
    app, key, store = _setup(tmp_path)

    status, answer = _words(app, key)

    assert (status, answer["error"]["code"]) == (404, "unknown_record")
    assert _files(store.root) == []
    assert run(_post(app, key, body=MARKER_METADATA))[0] == 201
    assert _words(app, key)[0] == 201


# Never a false acknowledgement.


def test_other_words_for_a_marker_that_has_some_are_refused_and_never_replace_them(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    _words(app, key)
    before = _digest(store.root)
    other = [{"at_ms": 50000, "speaker": "burooj", "bot": None, "text": "something else entirely"}]

    status, answer = _words(app, key, {**WORDS, "transcript": other})
    fewer, _ = _words(app, key, {**WORDS, "transcript": WORDS_LINES[:1]})

    assert (status, answer["error"]["code"]) == (409, "idempotency_key_conflict")
    assert fewer == 409
    assert "something else" not in json.dumps(answer)
    assert _digest(store.root) == before


@pytest.mark.parametrize("change", [{"call_id": "c_another_call"}, {"at_ms": 51751}], ids=["call", "moment"])
def test_words_for_a_different_call_or_moment_than_the_marker_are_a_conflict(tmp_path, change):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    before = _digest(store.root)

    status, answer = _words(app, key, {**WORDS, **change, "transcript": [{**WORDS_LINES[0], "at_ms": 30000}]})

    assert (status, answer["error"]["code"]) == (409, "idempotency_key_conflict")
    assert _digest(store.root) == before


def test_words_for_a_tap_or_timings_record_are_a_conflict(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=TAP))
    run(_post(app, key, body=TIMINGS))
    before = _digest(store.root)

    for record_id in (TAP["record_id"], TIMINGS["record_id"]):
        status, answer = _words(app, key, {**WORDS, "record_id": record_id})
        assert (status, answer["error"]["code"]) == (409, "idempotency_key_conflict")
    assert _digest(store.root) == before


def test_another_devices_words_are_refused_as_if_the_marker_were_not_there(tmp_path):
    app, key, other, store = _setup_devices(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    before = _digest(store.root)

    status, answer = _words(app, other)

    assert (status, answer["error"]["code"]) == (404, "unknown_record")
    assert _digest(store.root) == before
    assert _words(app, key)[0] == 201, "the marker's own device can still attach"


def test_the_same_record_id_with_different_metadata_is_a_conflict_not_a_success(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=TAP))
    before = _digest(store.root)
    changes = [{"felt": "good"}, {"call_id": "c_another_call"}, {"bot": "rose"}, {"at": "2026-12-13T21:04:06.000Z"},
               {"settings": {**SETTINGS, "pause_ms": 900}}, {"settings": {**SETTINGS, "hands_free": False}}]

    for change in changes:
        status, answer = run(_post(app, key, body={**TAP, **change}))
        assert (status, answer["error"]["code"]) == (409, "idempotency_key_conflict"), change
        assert "duplicate" not in answer and "stored" not in answer
    assert _digest(store.root) == before


def test_a_marker_and_timings_with_the_same_id_as_a_stored_record_are_a_conflict(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER))
    run(_post(app, key, body=TIMINGS))

    marker_status, _ = run(_post(app, key, body={**MARKER, "during": "playing"}))
    kind_status, _ = run(_post(app, key, body={**TAP, "record_id": "fb_mark_0001"}))
    turns = json.loads(json.dumps(TIMINGS))
    turns["turns"][0]["first_audio_ms"] = 1
    timings_status, _ = run(_post(app, key, body=turns))

    assert (marker_status, kind_status, timings_status) == (409, 409, 409)


def test_the_same_record_id_from_another_device_is_a_conflict_and_stores_nothing(tmp_path):
    app, key, other, store = _setup_devices(tmp_path)
    run(_post(app, key, body=TAP))
    before = _digest(store.root)

    status, answer = run(_post(app, other, body=TAP))

    assert (status, answer["error"]["code"]) == (409, "idempotency_key_conflict")
    assert _digest(store.root) == before
    assert json.loads(_files(store.root)[0].read_text("utf-8"))["device"] == "radio-test"


def test_a_genuine_retry_still_works_whatever_words_it_carries_and_whenever_it_comes(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_T214))
    run(_post(app, key, body=TIMINGS))
    run(_post(app, key, body=TAP))
    before = _digest(store.root)
    retried_with_other_words = {**MARKER_T214, "transcript": [{"at_ms": 1, "speaker": "burooj", "bot": None, "text": "else"}]}

    answers = [run(_post(app, key, body=body)) for body in (MARKER_T214, retried_with_other_words, TIMINGS, TAP, {**TAP, "note": "n"})]

    assert [(status, a["duplicate"]) for status, a in answers] == [(200, True)] * 5
    assert _digest(store.root) == before


def test_a_record_stored_before_t394_with_its_transcript_is_still_acknowledged_on_a_genuine_retry(tmp_path):
    # What the intake before T-394 wrote: the transcript inside the record. Synthetic, written by hand.
    app, key, store = _setup(tmp_path)
    day = store.root / "2026-12-20"
    day.mkdir(parents=True)
    legacy = {"contract": "v0", **MARKER_T214, "device": "radio-test",
              "received_at": "2026-12-20T00:00:00.000Z"}
    (day / "fb_mark_0001.json").write_text(json.dumps(legacy))
    before = _digest(store.root)

    base = run(_post(app, key, body=MARKER_T214))
    same = _words(app, key, {**WORDS, "transcript": MARKER_T214["transcript"]})
    other = _words(app, key)

    assert (base[0], base[1]["duplicate"]) == (200, True)
    assert (same[0], same[1]["duplicate"]) == (200, True), "the words already kept are the same words"
    assert other[0] == 409, "a legacy marker's kept words are not replaced either"
    assert _digest(store.root) == before


def test_a_report_of_a_store_holding_a_legacy_marker_still_prints_no_words_by_default(tmp_path):
    app, key, store = _setup(tmp_path)
    day = store.root / "2026-12-20"
    day.mkdir(parents=True)
    legacy = {"contract": "v0", **MARKER_T214, "device": "radio-test", "received_at": "2026-12-20T00:00:00.000Z"}
    legacy["settings"] = {**SETTINGS, "summary": SECRET_WORDS, "mode": SECRET_WORDS}
    (day / "fb_mark_0001.json").write_text(json.dumps(legacy))

    plain = _report(store.root)
    as_json = _report(store.root, "--json")

    assert SECRET_WORDS not in plain.stdout + as_json.stdout
    assert "words kept, 3 lines" in plain.stdout and "words attached" not in plain.stdout
    assert "summary=" not in plain.stdout + as_json.stdout
    assert SECRET_WORDS in _report(store.root, "--show-transcripts").stdout, "the words are there for the agent who asks"


# The opt-in keeps the marker's retention, quota and privacy.


def test_attached_words_die_with_their_marker_on_the_markers_clock_not_the_words(tmp_path):
    clock = Clock()
    app, key, store = _setup(tmp_path, clock=clock)
    run(_post(app, key, body=MARKER_METADATA))
    day = _files(store.root)[0].parent
    clock.now += 20 * 24 * 3600
    assert _words(app, key)[0] == 201
    assert _files(store.root)[0].parent == day, "the words moved the marker into a newer day"

    clock.now += 11 * 24 * 3600  # 31 days after the marker, 11 after its words
    store.prune()

    assert _files(store.root) == [], "the words outlived their marker"


def test_words_for_a_marker_whose_day_has_gone_are_unknown(tmp_path):
    clock = Clock()
    app, key, store = _setup(tmp_path, clock=clock)
    run(_post(app, key, body=MARKER_METADATA))
    clock.now += 31 * 24 * 3600

    status, answer = _words(app, key)

    assert (status, answer["error"]["code"]) == (404, "unknown_record")
    assert _files(store.root) == []


def test_attaching_words_is_not_a_new_record_so_it_is_not_held_by_the_daily_quota(tmp_path, monkeypatch):
    monkeypatch.setattr(feedback, "MAX_RECORDS_PER_DAY", 1)
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    assert run(_post(app, key, body=TAP))[0] == 429

    assert _words(app, key)[0] == 201


def test_the_store_with_words_attached_still_holds_only_private_json_records_and_no_audio(tmp_path):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    _words(app, key)
    run(_post(app, key, body=TIMINGS))

    found = subprocess.run([str(REPO_ROOT / "plugin" / "proof" / "feedback-no-audio.sh"), str(store.root)],
                           capture_output=True, text=True)

    assert found.returncode == 0, found.stdout + found.stderr
    assert "2 record file(s)" in found.stdout
    assert SECRET_WORDS not in found.stdout
    assert [stat.S_IMODE(p.stat().st_mode) for p in _files(store.root)] == [0o600, 0o600]
    assert stat.S_IMODE(store.root.stat().st_mode) == 0o700


def test_a_failed_attach_leaves_the_marker_whole_and_leaks_nothing(tmp_path, monkeypatch):
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=Clock())
    store.save(feedback.validate(MARKER_METADATA), "radio-test")
    before = _digest(store.root)
    words = feedback.validate_words(WORDS)

    def broken(_fd, _mode):
        raise OSError(5, "I/O error")
    monkeypatch.setattr(feedback.os, "fchmod", broken)
    fds = _open_fds()
    for _ in range(5):
        with pytest.raises(OSError):
            store.attach_words(words, "radio-test")

    assert _open_fds() == fds, "a descriptor leaked"
    assert _digest(store.root) == before, "a failed attach changed the record, or left a half-written file"


def test_two_attaches_at_once_leave_one_complete_set_of_words(tmp_path):
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=Clock())
    store.save(feedback.validate(MARKER_METADATA), "radio-test")
    a = feedback.validate_words(WORDS)
    b = feedback.validate_words({**WORDS, "transcript": WORDS_LINES[:1]})
    results: list[str] = []
    start = threading.Barrier(8)

    def attach(words):
        start.wait()
        try:
            results.append("duplicate" if store.attach_words(words, "radio-test")[1] else "attached")
        except feedback.Refused as refused:
            results.append(refused.code)

    threads = [threading.Thread(target=attach, args=(a if n % 2 else b,)) for n in range(8)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    assert results.count("attached") == 1, results
    kept = _record(store)["transcript"]
    assert kept in (a["transcript"], b["transcript"]), "the words are a mix of two requests"
    assert set(results) <= {"attached", "duplicate", "idempotency_key_conflict"}
    assert len(_files(store.root)) == 1


def test_two_sends_of_the_same_new_mark_at_once_store_one_record(tmp_path):
    store = feedback.FeedbackStore(tmp_path / "feedback", clock=Clock())
    record = feedback.validate(MARKER_METADATA)
    results: list[bool] = []
    start = threading.Barrier(6)

    def send():
        start.wait()
        results.append(store.save(record, "radio-test")[1])

    threads = [threading.Thread(target=send) for _ in range(6)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    assert sorted(results) == [False] + [True] * 5
    assert len(_files(store.root)) == 1

@pytest.mark.parametrize("line", [
    WORDS_LINES + [WORDS_LINES[0]], [WORDS_LINES[0]] * 2, [WORDS_LINES[1]],
    [WORDS_LINES[0], {**WORDS_LINES[1], "bot": "rose"}],
    [WORDS_LINES[0], {**WORDS_LINES[1], "speaker": "hermes", "bot": None}],
    [WORDS_LINES[0], {**WORDS_LINES[1], "speaker": "radio", "bot": None}],
])
def test_only_one_matching_exchange_is_eligible(tmp_path, line):
    app, key, store = _setup(tmp_path)
    run(_post(app, key, body=MARKER_METADATA))
    before = _digest(store.root)
    assert _words(app, key, {**WORDS, "transcript": line})[0] == 400
    assert _digest(store.root) == before


def _live_words(speaker):
    return {**WORDS, "transcript": [
        {"at_ms": 41900, "speaker": "burooj", "bot": None, "text": "Synthetic question."},
        {"at_ms": 42920, "speaker": speaker, "bot": None, "text": "Synthetic reply."},
    ]}


@pytest.mark.parametrize("speaker", ["hermes", "radio"])
def test_live_feedback_from_either_phone_keeps_only_opted_in_radio_words(tmp_path, speaker):
    app, key, store = _setup(tmp_path)
    marker = {**MARKER_METADATA, "mode": "live", "bot": "hermes"}
    words = _live_words(speaker)
    check_fixture("feedback-words-live.json", _live_words("radio"))
    # Even older phones also put words on the base request. Those words must still be dropped.
    base = {**marker, "transcript": words["transcript"]} if speaker == "hermes" else marker
    assert run(_post(app, key, body=base))[0] == 201
    assert "transcript" not in _record(store)
    assert _words(app, key)[0] == 400  # A bot reply cannot stand in for Radio.
    assert _words(app, key, words)[0] == 201
    assert _record(store)["transcript"] == _live_words("radio")["transcript"]
    assert _record(store)["bot"] == "hermes"
    before = _digest(store.root)
    assert run(_post(app, key, body=marker))[0] == 200
    assert _words(app, key, _live_words("hermes"))[0] == 200
    assert _words(app, key, _live_words("radio"))[0] == 200
    assert "Synthetic reply." not in _report(store.root).stdout
    assert "radio: Synthetic reply." in _report(store.root, "--show-transcripts").stdout
    assert _digest(store.root) == before


def test_old_live_feedback_reads_as_radio_and_retries_without_rewriting_the_record(tmp_path):
    app, key, store = _setup(tmp_path)
    marker = {**MARKER_METADATA, "mode": "live", "bot": "hermes"}
    assert run(_post(app, key, body=marker))[0] == 201
    path = store.find(marker["record_id"])
    old = {**_record(store), "transcript": _live_words("hermes")["transcript"]}
    path.write_text(json.dumps(old), encoding="utf-8")
    before = _digest(store.root)
    assert store._read(path)["transcript"] == _live_words("radio")["transcript"]
    private = _report(store.root, "--json").stdout
    assert "Synthetic reply." not in private
    assert json.loads(private)[0]["moments"][0]["bot"] == "hermes"
    assert "radio: Synthetic reply." in _report(store.root, "--show-transcripts").stdout
    for speaker in ("hermes", "radio"):
        assert _words(app, key, _live_words(speaker))[0] == 200
    changed = _live_words("radio")
    changed["transcript"][1]["text"] = "Different reply."
    assert _words(app, key, changed)[0] == 409
    assert _digest(store.root) == before


def test_direct_feedback_keeps_the_hermes_bot_as_a_bot(tmp_path):
    app, key, store = _setup(tmp_path)
    assert run(_post(app, key, body={**MARKER_METADATA, "bot": "hermes"}))[0] == 201
    lines = [WORDS_LINES[0], {**WORDS_LINES[1], "bot": "hermes"}]
    assert _words(app, key, {**WORDS, "transcript": lines})[0] == 201
    assert _record(store)["transcript"] == lines


@pytest.mark.parametrize("extra", [{"voice_engine": "word"}, {"hands_free": "word"}, {"pause_ms": "word"},
                                   {"extension": "a" * 65}, {"extension": []}, {"extension": {}},
                                   {"bad key": True}, {"x" * 49: False}])
def test_invalid_settings_are_refused(tmp_path, extra):
    app, key, store = _setup(tmp_path)
    assert run(_post(app, key, body={**MARKER_METADATA, "settings": {**SETTINGS, **extra}}))[0] == 400
    assert _files(store.root) == []


@pytest.mark.parametrize("settings", [{}, {"extension": True}, {f"x{i}": i for i in range(32)} | {"hands_free": True}])
def test_at_least_one_known_setting_and_at_most_32_total_are_required(tmp_path, settings):
    app, key, store = _setup(tmp_path)
    assert run(_post(app, key, body={**TAP, "settings": settings}))[0] == 400
    assert _files(store.root) == []


def test_v0_scalar_extensions_are_discarded_before_storage_and_duplicate_checks(tmp_path):
    app, key, store = _setup(tmp_path)
    settings = {**SETTINGS, "summary": SECRET_WORDS, "transcript": "example", "x": 0.5, "y": False, "z": None}
    assert run(_post(app, key, body={**MARKER_METADATA, "settings": settings}))[0] == 201
    assert _record(store)["settings"] == SETTINGS
    assert run(_post(app, key, body=MARKER_METADATA))[0] == 200
    # Pre-T-394 intake persisted the extensions. A retry still matches, without rewriting that record.
    path = store.find(MARKER_METADATA["record_id"])
    path.write_text(json.dumps({**_record(store), "settings": settings}), encoding="utf-8")
    before = _digest(store.root)
    assert run(_post(app, key, body=MARKER_METADATA))[0] == 200
    assert _digest(store.root) == before
