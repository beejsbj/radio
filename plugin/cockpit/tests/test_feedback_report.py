"""The grouping report's wait (T-310): Feel shows the wait from Burooj's last word to a meaningful
answer apart from cues and progress, with stalls, misses and missing values, by route and lock, and
reads records from before T-310 without inventing precision.

Every record goes through the real intake first, so the report reads what the plugin stores. The
records are the contract fixtures (the app's tests send the same) and synthetic variations of them.
"""

from __future__ import annotations

import hashlib
import json

from .conftest import run
from .test_feedback import (MARKER, MARKER_T214, SECRET_WORDS, SETTINGS, TIMINGS, TIMINGS_T214, WORDS, WORDS_LINES, _files,
                            _post, _report, _setup, _words)


def _store(tmp_path, *bodies):
    app, key, store = _setup(tmp_path)
    for body in bodies:
        status, answer = run(_post(app, key, body=body))
        assert status == 201, answer
    return store


def _json(store, *args):
    out = _report(store.root, "--json", *args)
    assert out.returncode == 0, out.stderr
    return json.loads(out.stdout)


def _turn(**change):
    turn = json.loads(json.dumps(TIMINGS["turns"][0]))
    turn.update(change)
    return turn


def _timings(record_id, *turns, call_id="c_0a1b2c3d4e5f"):
    return {**TIMINGS, "record_id": record_id, "call_id": call_id, "turns": list(turns)}


def test_the_wait_is_reported_apart_from_the_cue_and_the_progress_heard_before_it(tmp_path):
    [group] = _json(_store(tmp_path, TIMINGS))

    assert group["wait_ms"] == {"n": 1, "median": 6870, "p90": 6870, "worst": 6870}, \
        "the wait runs from the last word (2.0 s) to the answer's own first audio (8.87 s)"
    assert group["first_cue_ms"] == {"n": 2, "median": 590, "p90": 590, "worst": 590}
    assert group["first_progress_ms"] == {"n": 1, "median": 2040, "p90": 2040, "worst": 2040}
    parts = group["parts_ms"]
    assert parts["end_of_turn"]["median"] == 550
    assert parts["judge"]["median"] == 0
    assert parts["bot"] == {"n": 2, "median": 4550, "p90": 6020, "worst": 6020}
    assert parts["render"] == {"n": 1, "median": 300, "p90": 300, "worst": 300}
    assert group["stalls"] == {"replies_counted": 1, "replies_stalled": 1, "stalls": 1,
                               "stall_ms": {"n": 1, "median": 1500, "p90": 1500, "worst": 1500}, "replies_not_counted": 0}
    assert group["outcomes"] == {"spoken": 1, "no_answer": 1}
    assert group["missing"] == {"answer: no_answer": 1, "playback_end: no_answer": 1, "speak: no_answer": 1,
                                "stalls: no_answer": 1}


def test_a_turn_with_no_answer_adds_nothing_to_the_wait(tmp_path):
    silent = _turn(turn_id="c_0a1b2c3d4e5f-turn-9", outcome="no_answer", first_audio_at_ms=None, first_audio_ms=None,
                   wait_from=None, speak_at_ms=None, playback_ended_at_ms=None, playback_end=None, stalls=None,
                   stall_ms=None, missing={"speak": "no_answer", "answer": "no_answer", "playback_end": "no_answer",
                                           "stalls": "no_answer"})
    [group] = _json(_store(tmp_path, _timings("fb_time_0009", silent)))

    assert group["wait_ms"] is None, "a turn with no reply is not a wait of 0"
    assert group["first_cue_ms"]["n"] == 1, "its cue is still counted, as a cue"
    assert group["outcomes"] == {"no_answer": 1}


def test_an_estimated_start_and_a_record_from_before_t310_are_kept_apart_from_the_measured_wait(tmp_path):
    estimated = _turn(turn_id="c_0a1b2c3d4e5f-turn-7", speech_ended_at_ms=None, end_of_turn_ms=None,
                      first_audio_ms=8870 - 2550, wait_from="turn_end", missing={"speech_end": "not_reported"})
    store = _store(tmp_path, TIMINGS, _timings("fb_time_0007", estimated, call_id="c_estimated"),
                   {**TIMINGS_T214, "record_id": "fb_time_0214", "bot": "otto",
                    "turns": [{**t, "bot": "otto"} for t in TIMINGS_T214["turns"]]})
    [group] = _json(store)

    assert group["wait_ms"]["n"] == 1 and group["wait_ms"]["median"] == 6870
    assert group["wait_estimated_ms"] == {"n": 1, "median": 6320, "p90": 6320, "worst": 6320}
    assert group["wait_before_t310_ms"] == {"n": 1, "median": 2070, "p90": 2070, "worst": 2070}
    assert group["missing"]["speech_end: not_reported"] == 1
    assert "route and lock not recorded (before T-310)" in group["by_place"]


def test_a_reply_whose_stalls_were_not_counted_is_not_a_reply_without_stalls(tmp_path):
    uncounted = _turn(turn_id="c_0a1b2c3d4e5f-turn-8", stalls=None, stall_ms=None, missing={"stalls": "not_reported"})
    [group] = _json(_store(tmp_path, _timings("fb_time_0008", uncounted)))

    assert group["stalls"]["replies_counted"] == 0
    assert group["stalls"]["replies_not_counted"] == 1
    assert group["stalls"]["stall_ms"] is None


def test_locked_bluetooth_and_the_speaker_are_compared_with_their_sample_size_tail_and_misses(tmp_path):
    speaker = [_turn(turn_id=f"c_speaker-turn-{i}", route="speaker", locked=False, first_audio_ms=ms, stalls=0,
                     stall_ms=0) for i, ms in enumerate([1800, 2000, 2200], 1)]
    bluetooth = [_turn(turn_id=f"c_bt-turn-{i}", first_audio_ms=ms) for i, ms in enumerate([2800, 3000, 9000], 1)]
    store = _store(tmp_path, _timings("fb_time_spk1", *speaker, call_id="c_speaker"),
                   _timings("fb_time_bt01", *bluetooth, TIMINGS["turns"][1], call_id="c_bt"))
    [group] = _json(store)

    places = group["by_place"]
    assert places["route=speaker, locked=false"] == {
        "turns": 3, "wait_ms": {"n": 3, "median": 2000, "p90": 2200, "worst": 2200}, "wait_estimated_ms": None,
        "wait_before_t310_ms": None, "replies_stalled": 0, "replies_counted": 3, "misses": 0, "interrupted": 0}
    assert places["route=bluetooth, locked=true"] == {
        "turns": 4, "wait_ms": {"n": 3, "median": 3000, "p90": 9000, "worst": 9000}, "wait_estimated_ms": None,
        "wait_before_t310_ms": None, "replies_stalled": 3, "replies_counted": 3, "misses": 1, "interrupted": 0}


def test_a_marker_names_the_turn_it_was_about_and_that_turns_wait(tmp_path):
    playing = {**MARKER, "record_id": "fb_mark_0002", "turn_id": "c_0a1b2c3d4e5f-turn-1", "during": "playing"}
    [group] = _json(_store(tmp_path, TIMINGS, playing, MARKER, {**MARKER_T214, "record_id": "fb_mark_0214"}))

    moments = {m["record_id"]: m for m in group["moments"]}
    assert moments["fb_mark_0002"]["during"] == "playing"
    assert moments["fb_mark_0002"]["turn"] == {"outcome": "spoken", "first_audio_ms": 6870, "wait_from": "speech_end",
                                               "stalls": 1, "stall_ms": 1500, "playback_end": "finished"}
    assert moments["fb_mark_0001"]["turn"] == "its timings are not in this window"
    assert moments["fb_mark_0214"]["turn"] == "not recorded (marker from before T-310)"
    assert "during" not in moments["fb_mark_0214"], "an old marker is given no moment it didn't record"


def test_the_plain_report_says_the_wait_apart_from_the_cue(tmp_path):
    store = _store(tmp_path, TIMINGS, {**TIMINGS_T214, "record_id": "fb_time_0214"})

    plain = _report(store.root)

    assert plain.returncode == 0, plain.stderr
    assert "wait, last word to answer audio: median 6870 ms, p90 6870 ms, worst 6870 ms (n=1)" in plain.stdout
    assert "first cue heard: median 590 ms" in plain.stdout
    assert "first audio, records from before T-310 (start may be the turn's end)" in plain.stdout
    assert "stalls: 1 of 1 counted replies stalled" in plain.stdout
    assert "records by device: radio-test 2" in plain.stdout
    assert SETTINGS["voice_engine"] in plain.stdout


def test_a_listening_mark_is_said_to_be_about_the_newest_turn_only_perhaps(tmp_path):
    # PR #43 round 3 (Sonnet 4): "listening" is neither waiting nor hearing a reply: Burooj talking, or a quiet
    # call. The mark names the newest turn sent before it, which it may not be about.
    listening = {**MARKER, "record_id": "fb_mark_0003", "turn_id": "c_0a1b2c3d4e5f-turn-1", "during": "listening"}
    playing = {**MARKER, "record_id": "fb_mark_0004", "turn_id": "c_0a1b2c3d4e5f-turn-1", "during": "playing"}
    store = _store(tmp_path, TIMINGS, listening, playing)

    plain = _report(store.root).stdout

    [heard] = [line for line in plain.splitlines() if "fb_mark_0003" in line]
    assert "listening (not waiting or hearing a reply) on c_0a1b2c3d4e5f-turn-1, the newest turn before it, which it may not be about:" in heard
    [played] = [line for line in plain.splitlines() if "fb_mark_0004" in line]
    assert "playing on c_0a1b2c3d4e5f-turn-1: spoken" in played


def test_each_places_line_says_its_estimated_and_pre_t310_waits_apart_from_the_measured_one(tmp_path):
    # T-351 (CodeRabbit on #43): a place whose only wait was estimated, or older than T-310, printed "wait none".
    estimated = _turn(turn_id="c_0a1b2c3d4e5f-turn-7", speech_ended_at_ms=None, end_of_turn_ms=None,
                      first_audio_ms=8870 - 2550, wait_from="turn_end", missing={"speech_end": "not_reported"},
                      route="speaker", locked=False)
    store = _store(tmp_path, _timings("fb_time_0007", estimated, call_id="c_estimated"),
                   {**TIMINGS_T214, "record_id": "fb_time_0214", "bot": "otto",
                    "turns": [{**t, "bot": "otto"} for t in TIMINGS_T214["turns"]]})

    plain = _report(store.root)

    assert plain.returncode == 0, plain.stderr
    lines = {line.split(":", 1)[0]: line for line in plain.stdout.splitlines() if line.startswith("- ")}
    speaker = lines["- route=speaker, locked=false"]
    assert "wait none" in speaker, "no wait was measured from the last word"
    assert "estimated from the turn's end median 6320 ms" in speaker
    old = lines["- route and lock not recorded (before T-310)"]
    assert "before T-310 median 2070 ms" in old


# T-394: one metadata-only mark goes through the grouping the agent already uses, and joins the wait of the turn
# it was about, with no words, no filing and nothing new on disk. Synthetic; the record ids are invented.

TURN_ONE = "c_0a1b2c3d4e5f-turn-1"


def _tree(root):
    return {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in _files(root)}


def test_a_metadata_only_mark_joins_the_wait_it_was_about_without_any_words_and_files_nothing(tmp_path):
    mark = {**MARKER, "record_id": "fb_mark_0394", "turn_id": TURN_ONE, "during": "playing", "transcript": []}
    store = _store(tmp_path, TIMINGS, mark)
    before = _tree(store.root)

    first = _report(store.root)
    again = _report(store.root)
    as_json = json.loads(_report(store.root, "--json").stdout)
    shown = _report(store.root, "--show-transcripts")

    assert first.returncode == 0, first.stderr
    assert first.stdout == again.stdout, "the exercise is not repeatable"
    [group] = as_json
    assert (group["calls"], group["markers"]) == (1, 1), "the mark is grouped under its call's arrangement"
    [moment] = group["moments"]
    assert moment["record_id"] == "fb_mark_0394" and moment["lines"] == 0
    assert moment["turn"] == {"outcome": "spoken", "first_audio_ms": 6870, "wait_from": "speech_end",
                              "stalls": 1, "stall_ms": 1500, "playback_end": "finished"}, \
        "the mark joined the turn's own wait, not a cue's"
    [line] = [text for text in first.stdout.splitlines() if "fb_mark_0394" in text]
    assert "no words kept" in line and "wait 6870 ms from speech_end" in line
    assert "transcript" not in moment and "transcript" not in json.dumps(as_json)
    assert shown.stdout == first.stdout, "--show-transcripts found words that were never kept"
    assert all("transcript" not in json.loads(p.read_text("utf-8")) for p in _files(store.root) if "mark" in p.name)
    assert _tree(store.root) == before, "reading the report changed the store"


def test_a_mark_that_asked_for_its_words_shows_only_that_it_has_them_until_the_agent_asks(tmp_path):
    mark = {**MARKER, "record_id": "fb_mark_0001", "turn_id": TURN_ONE, "during": "playing", "transcript": []}
    app, key, store = _setup(tmp_path)
    for body in (TIMINGS, mark):
        assert run(_post(app, key, body=body))[0] == 201
    assert _words(app, key, {**WORDS, "record_id": "fb_mark_0001"})[0] == 201

    plain = _report(store.root)
    as_json = _report(store.root, "--json")
    shown = _report(store.root, "--show-transcripts")

    assert SECRET_WORDS not in plain.stdout + as_json.stdout, "the report printed the words without being asked"
    assert f"words attached, {len(WORDS_LINES)} lines" in plain.stdout
    assert SECRET_WORDS in shown.stdout
