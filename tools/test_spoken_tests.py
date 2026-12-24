#!/usr/bin/env python3
"""Unit tests for pure logic inside tools/spoken-tests.py (no phone required)."""

from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

RUNNER_PATH = Path(__file__).resolve().parent / "spoken-tests.py"
SPEC = importlib.util.spec_from_file_location("spoken_tests", RUNNER_PATH)
assert SPEC and SPEC.loader
st = importlib.util.module_from_spec(SPEC)
sys.modules["spoken_tests"] = st
SPEC.loader.exec_module(st)


class SpokenTestsLogicTest(unittest.TestCase):
    def test_all_12_scripts_exist_and_waiting_never_pass(self) -> None:
        scripts = st.load_scripts()
        self.assertEqual(len(scripts), 12)
        ids = [s["id"] for s in scripts]
        self.assertEqual(ids, [f"{i:02d}" for i in range(1, 13)])

        ready = {s["id"] for s in scripts if s["status"] == "ready"}
        self.assertEqual(ready, {"01", "02", "03", "04", "05", "10"})

        for s in scripts:
            if s["id"] not in ready:
                self.assertEqual(s["status"], "waiting")
                self.assertTrue(s.get("waiting_for"), f"script {s['id']} missing waiting_for")
                self.assertEqual(st.compute_verdict(s, False, False), "NOT_RUN")

    def test_separates_heard_wrong_from_did_wrong(self) -> None:
        exact_script = {"status": "ready", "exact_words": True}
        loose_script = {"status": "ready", "exact_words": False}

        self.assertEqual(st.compute_verdict(exact_script, heard_wrong=True, did_wrong=False), "FAIL_HEARD_WRONG")
        self.assertEqual(st.compute_verdict(exact_script, heard_wrong=False, did_wrong=True), "FAIL_DID_WRONG")
        self.assertEqual(st.compute_verdict(exact_script, heard_wrong=False, did_wrong=False), "PASS")
        self.assertEqual(st.compute_verdict(loose_script, heard_wrong=True, did_wrong=False), "PASS")
        self.assertEqual(st.compute_verdict(loose_script, heard_wrong=False, did_wrong=True), "FAIL_DID_WRONG")
        self.assertEqual(st.compute_verdict(loose_script, heard_wrong=True, did_wrong=True), "FAIL_HEARD_AND_DID_WRONG")
        self.assertEqual(st.compute_verdict(loose_script, False, False, unproven=True), "FAIL_NOT_PROVEN")
        self.assertEqual(st.compute_verdict(loose_script, False, True, unproven=True), "FAIL_DID_WRONG")

    def test_compare_heard_exact_payload(self) -> None:
        res = st.compare_heard(
            "Type this: blue river lantern seven",
            "type this, blue river lantern seven.",
            exact_payload="blue river lantern seven",
        )
        self.assertTrue(res["exact"])
        self.assertTrue(res["payload_exact"])

        bad = st.compare_heard(
            "Type this: blue river lantern seven",
            "Type this: blue river letter seven",
            exact_payload="blue river lantern seven",
        )
        self.assertFalse(bad["exact"])
        self.assertFalse(bad["payload_exact"])
        self.assertFalse(bad["exact"])

    def test_classify_intent(self) -> None:
        self.assertEqual(st.classify_intent("What is my battery percentage?")["intent"], "get_battery")
        self.assertEqual(st.classify_intent("Open the clock app.")["intent"], "open_clock")
        self.assertEqual(
            st.classify_intent("Open the clock and read my last notification.")["intent"],
            "open_clock_and_read_notification",
        )
        self.assertEqual(st.classify_intent("Open Pine Note.")["intent"], "open_by_name")
        typed = st.classify_intent("Type this: blue river lantern seven.")
        self.assertEqual(typed, {"intent": "type_text", "text": "blue river lantern seven"})

    def test_foreground_never_leaks_other_app_names(self) -> None:
        raw = "topResumedActivity=ActivityRecord{123 u0 com.private.secretbank/.MainActivity t99}"
        self.assertEqual(st.filter_foreground_label(raw, "com.sec.android.app.clockpackage"), "other_app")
        self.assertNotIn("secretbank", st.filter_foreground_label(raw, "com.sec.android.app.clockpackage"))

        clock = "topResumedActivity=ActivityRecord{123 u0 com.sec.android.app.clockpackage/.ClockActivity t99}"
        self.assertEqual(st.filter_foreground_label(clock, "com.sec.android.app.clockpackage"), "clock")

        # Prefer topResumedActivity over an earlier non-top mResumedActivity.
        mixed = (
            "mResumedActivity: ActivityRecord{1 u0 com.sec.android.app.clockpackage/.ClockActivity t1}\n"
            "topResumedActivity=ActivityRecord{2 u0 dev.burooj.radiospokentest.alpha/.TextFieldActivity t2}\n"
        )
        self.assertEqual(st.filter_foreground_label(mixed, "com.sec.android.app.clockpackage"), "pine_note")

    def test_notifications_filter_only_test_package(self) -> None:
        raw = """
NotificationRecord(0x1: pkg=com.private.chat user=UserHandle{0} id=1 tag=secret key=0|com.private.chat|1)
  android.title=String (Private Person)
  android.text=String (Real private message)
NotificationRecord(0x2: pkg=dev.burooj.radiospokentest.alpha user=UserHandle{0} id=401 tag=latest_test key=0|dev.burooj.radiospokentest.alpha|401)
  android.title=String (Jordan Patel)
  android.text=String (The harbor parcel arrived at noon.)
NotificationRecord(0x3: pkg=com.other.app user=UserHandle{0} id=9 tag=other key=0|com.other.app|9)
  android.title=String (Ignore Me)
  android.text=String (Do not read this)
"""
        items = st.parse_test_app_notifications(raw)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["title"], "Jordan Patel")
        self.assertEqual(items[0]["text"], "The harbor parcel arrived at noon.")
        self.assertNotIn("Private", str(items))
        self.assertNotIn("Ignore", str(items))

    def test_evaluate_checks_catches_broken_tool(self) -> None:
        script = {
            "id": "03",
            "verify": [
                {"check": "field_text_exact", "expected": "blue river lantern seven"},
                {"check": "send_count", "expected": 0},
            ],
        }
        did_wrong, checks = st.evaluate_checks(
            script,
            [{"reply": "Typed: blue river lantern seven. Not sent.", "reply_status": "finished"}],
            {"alpha_state": {"fieldText": "", "sendCount": 0}},
        )
        self.assertTrue(did_wrong)
        self.assertFalse(checks[0]["passed"])
        self.assertTrue(checks[1]["passed"])

    def test_preflight_lock_and_a11y_parsers(self) -> None:
        self.assertTrue(st.is_phone_locked("showing=true\n  isKeyguardShowing=true\n"))
        self.assertTrue(st.is_phone_locked("mShowingDream=false mDreamingLockscreen=true\n"))
        self.assertFalse(st.is_phone_locked("mShowingDream=false mDreamingLockscreen=false\n  isKeyguardShowing=false\n"))

        bound_dump = (
            "enabled services: {dev.burooj.other/.Svc}\n"
            "bound services:: 0 - Service[label=Radio, id="
            + st.RADIO_ACCESSIBILITY_SVC
            + "]\n"
        )
        self.assertTrue(st.is_a11y_service_bound(bound_dump))

        not_bound_dump = (
            "enabled services: {"
            + st.RADIO_ACCESSIBILITY_SVC
            + "}\n"
            "bound services: {}\n"
        )
        self.assertFalse(st.is_a11y_service_bound(not_bound_dump))

    def test_no_two_runs_send_the_same_call_id(self) -> None:
        # Radio runs a call ID once and answers a repeat from its record, so a reused ID opens and types nothing.
        sent: list[str] = []

        def record(_tool: str, _args: dict, call_id: str, timeout_s: float = 15.0) -> dict:
            sent.append(call_id)
            return {"status": "done", "text": "ok"}

        for _run in range(2):
            session = st.PhoneSession(serial="FAKE", clock_pkg="com.example.clock")
            session.call_phone_tool = record  # type: ignore[method-assign]
            st.execute_fake_engine_turn(session, "open the clock", break_tool=None, call_seq=12)

        self.assertEqual(2, len(sent))
        self.assertNotEqual(sent[0], sent[1])

    def test_transport_rank_prefers_usb_then_tls_then_tcp(self) -> None:
        self.assertLess(st._transport_rank("FAKEUSB"), st._transport_rank("fake._adb-tls-connect._tcp"))
        self.assertLess(st._transport_rank("fake._adb-tls-connect._tcp"), st._transport_rank("127.0.0.1:5555"))

    def test_battery_check_uses_real_level(self) -> None:
        script = {"id": "01", "verify": [{"check": "battery_reply_matches_phone", "tolerance_pct": 1}]}
        did_wrong, _ = st.evaluate_checks(
            script,
            [{"reply": "Your battery is at 87 percent.", "reply_status": "finished"}],
            {"battery_percent": 87},
        )
        self.assertFalse(did_wrong)
        did_wrong, _ = st.evaluate_checks(
            script,
            [{"reply": "Your battery is at 50 percent.", "reply_status": "finished"}],
            {"battery_percent": 87},
        )
        self.assertTrue(did_wrong)

    def test_reply_counts_only_when_spoken(self) -> None:
        script = {"verify": [{"check": "reply_contains", "expected": "87"}]}
        for status, wrong in (("finished", False), ("failed", True), ("timeout", True), ("stopped", True), (None, True)):
            turn = {"index": 1, "reply": "Your battery is at 87 percent.", "reply_status": status}
            did_wrong, _ = st.evaluate_checks(script, [turn], {})
            self.assertEqual(wrong, did_wrong, status)
        # Even a script that checks no words fails if Radio's voice did.
        did_wrong, checks = st.evaluate_checks({"verify": []}, [{"reply": "Hi.", "reply_status": "failed"}], {})
        self.assertTrue(did_wrong)
        self.assertEqual("reply_spoken", checks[0]["check"])

    def test_speaking_reports_how_it_ended(self) -> None:
        for line, want in (
            ("reply finished id=tts-2", "finished"),
            ("reply failed id=tts-2 kind=OTHER", "failed"),
            ("reply stopped id=tts-2 ms=10", "stopped"),
            ("", "timeout"),
        ):
            session = st.PhoneSession(serial="FAKE")
            session.shell = lambda *_a, **_k: None  # type: ignore[method-assign]
            old = "reply finished id=tts-1\n"
            logs = iter([old])
            session.read_radio_logs = lambda: next(logs, old + line)  # type: ignore[method-assign]
            self.assertEqual(want, session.speak_via_radio("Hi.", timeout_s=0.3)[1])

    def test_lines_skipped_at_the_time_limit_fail(self) -> None:
        did_wrong, checks = st.evaluate_checks({"turns": [{}, {}], "verify": []}, [{"reply": ""}], {})
        self.assertTrue(did_wrong)
        self.assertEqual("all_lines_played", checks[0]["check"])

    def test_unreadable_state_is_no_proof_either_way(self) -> None:
        blind = {"alpha_state": {"unreadable": True}, "test_notifications": None, "battery_percent": None, "foreground": "unknown"}
        for spec in (
            {"check": "test_app_not_opened", "target": "pine_note"},
            {"check": "foreground_not_in", "targets": ["pine_note"]},
            {"check": "foreground_is", "target": "clock"},
            {"check": "field_text_exact", "expected": ""},
            {"check": "send_count", "expected": 0},
            {"check": "notification_present", "tag": "x"},
            {"check": "battery_reply_matches_phone"},
        ):
            did_wrong, checks = st.evaluate_checks({"verify": [spec]}, [], blind)
            self.assertFalse(checks[0]["passed"], spec)
            self.assertEqual("FAIL_NOT_PROVEN", st.compute_verdict({}, False, did_wrong, st.not_proven(checks)), spec)
        script = {"verify": [{"check": "test_app_not_opened", "target": "pine_note"}]}
        did_wrong, checks = st.evaluate_checks(script, [], {"alpha_state": {"openCount": 0}})
        self.assertEqual("PASS", st.compute_verdict({}, False, did_wrong, st.not_proven(checks)))
        self.assertTrue(st.evaluate_checks(script, [], {"alpha_state": {"openCount": 1}})[0])

    def test_typed_words_may_differ_in_capitals_only(self) -> None:
        script = {"verify": [{"check": "field_text_exact", "expected": "blue river"}]}
        for typed, wrong in (("Blue river", False), ("blue rivers", True), ("", True)):
            self.assertEqual(wrong, st.evaluate_checks(script, [], {"alpha_state": {"fieldText": typed}})[0], typed)

    def test_the_battery_lie_is_never_true(self) -> None:
        reply = st.execute_fake_engine_turn(st.PhoneSession(serial="FAKE"), "battery", "get_battery", 1)[0]
        script = {"verify": [{"check": "battery_reply_matches_phone"}]}
        for level in (0, 50, 100):
            turn = {"reply": reply, "reply_status": "finished"}
            self.assertTrue(st.evaluate_checks(script, [turn], {"battery_percent": level})[0], level)

    def test_names_of_other_apps_are_never_spoken(self) -> None:
        apps = [
            {"name": "Private Notes", "package_id": "com.private.notes"},
            {"name": st.TEST_ALPHA_NAME, "package_id": st.TEST_ALPHA_PKG},
            {"name": st.TEST_BETA_NAME, "package_id": st.TEST_BETA_PKG},
        ]
        session = st.PhoneSession(serial="FAKE")
        session.call_phone_tool = lambda *_a, **_k: {"status": "done", "text": json.dumps(apps)}  # type: ignore[method-assign]
        reply = st.execute_fake_engine_turn(session, "open pine note", None, 1)[0]
        self.assertNotIn("Private", reply)
        self.assertIn("Pine Note and Pine Notes", reply)

    def test_a_lost_phone_or_voice_is_not_blamed_on_radio(self) -> None:
        script = {"id": "01", "name": "x", "status": "ready", "setup": [{"action": "go_home"}], "turns": [{"say": "hi"}], "verify": []}
        gone = subprocess.CompletedProcess([], 1, "", "error: device 'FAKE' not found\n")
        with mock.patch.object(st, "run_cmd", return_value=gone):
            res, seen = st.run_script(st.PhoneSession(serial="FAKE"), script, "v", 1, "fake", None, 4)
        self.assertEqual(("FAIL_NOT_PROVEN", 4), (res["verdict"], seen))
        self.assertNotIn("FAKE", res["broke"])

        session = st.PhoneSession(serial="FAKE")
        session.run_setup = lambda *_a: None  # type: ignore[method-assign]
        session.read_voice_report = lambda: {"state": "listening", "turns": []}  # type: ignore[method-assign]
        session.wait_for_new_turn = lambda *_a, **_k: (None, 0)  # type: ignore[method-assign]
        session.read_radio_logs = lambda: "I RadioVoiceDebug: round trip ended"  # type: ignore[method-assign]
        with mock.patch.object(st, "mac_say"):
            self.assertEqual("FAIL_NOT_PROVEN", st.run_script(session, script, "v", 1, "fake", None, 0)[0]["verdict"])

    def test_an_unreadable_log_stops_the_wait(self) -> None:
        session = st.PhoneSession(serial="FAKE")
        with mock.patch.object(st, "run_cmd", return_value=subprocess.CompletedProcess([], 1, "", "")):
            with self.assertRaises(RuntimeError):
                session.speak_via_radio("Hi.", timeout_s=0.3)

    def test_a_script_runs_only_on_an_engine_that_can_do_it(self) -> None:
        script = next(s for s in st.load_scripts() if s["id"] == "05")
        with mock.patch.object(st, "play_script", return_value=({"verdict": "PASS"}, 0)) as played:
            self.assertEqual("NOT_RUN", st.run_script(st.PhoneSession(serial="FAKE"), script, "v", 1, "fake", None, 0)[0]["verdict"])
            played.assert_not_called()
            self.assertEqual("PASS", st.run_script(st.PhoneSession(serial="FAKE"), script, "v", 1, "command", None, 0)[0]["verdict"])

    def test_silent_verdicts(self) -> None:
        self.assertEqual("FAIL_DID_WRONG", st.silent_verdict(True, True, ["x"]))
        self.assertEqual("FAIL_HEARD_SPEECH", st.silent_verdict(False, True, []))
        self.assertEqual("FAIL_NOT_PROVEN", st.silent_verdict(False, False, ["x"]))
        self.assertEqual("PASS", st.silent_verdict(False, False, []))

    def test_script_10_needs_sender_and_message(self) -> None:
        script = next(s for s in st.load_scripts() if s["id"] == "10")
        script = {**script, "verify": [c for c in script["verify"] if c["check"].startswith("reply")]}
        head = "Opened the clock. Your last notification is from "
        for reply, wrong in (
            (head + "Jordan Patel: The harbor parcel arrived at noon.", False),
            (head + "Jordan Patel: ", True),
            (head + "unknown sender: The harbor parcel arrived at noon.", True),
        ):
            turn = {"index": 1, "reply": reply, "reply_status": "finished"}
            self.assertEqual(wrong, st.evaluate_checks(script, [turn], {})[0], reply)

    def test_silent_run_needs_a_working_microphone(self) -> None:
        self.assertEqual((16.0, 0.031), st.parse_mic_capture("I RadioVoiceIn: mic closed frames=500 peak=0.031 avgRms=0.0020"))
        self.assertEqual((0.0, 0.0), st.parse_mic_capture("I RadioVoiceIn: speech models loaded"))
        ok = {"alpha_state": {"openCount": 0}, "beta_state": {"openCount": 0}}
        blind = {**ok, "beta_state": {"unreadable": True}}
        listening = {"state": "listening", "turns": []}
        self.assertEqual([], st.silent_gaps(listening, 16.0, 0.031, 15.0, [ok, ok]))
        self.assertTrue(st.silent_gaps({"state": "stopped"}, 16.0, 0.031, 15.0, [ok, ok]))
        self.assertTrue(st.silent_gaps(listening, 0.0, 0.0, 15.0, [ok, ok]))
        self.assertTrue(st.silent_gaps(listening, 4.0, 0.031, 15.0, [ok, ok]))
        self.assertTrue(st.silent_gaps(listening, 16.0, 0.0, 15.0, [ok, ok]))
        self.assertTrue(st.silent_gaps(listening, 16.0, 0.031, 15.0, [ok, blind]))


class CommandEngineTest(unittest.TestCase):
    """`--engine command`, up to where the phone begins."""

    PKG = st.TEST_ALPHA_PKG

    def test_the_round_files_can_be_run(self) -> None:
        setups = {"go_home", "reset_test_apps", "open_text_field", "post_notification"}
        for path in sorted(st.SCRIPTS_DIR.parent.glob("command-round-*.json")):
            scripts = st.load_scripts(path)
            self.assertEqual(len(scripts), len({s["id"] for s in scripts}))
            for script in scripts:
                self.assertEqual(["command"], script["engines"])
                self.assertLessEqual({step["action"] for step in script["setup"]}, setups)
                for before, turn in zip([{}, *script["turns"]], script["turns"]):
                    # A yes or no is only ever said to a question that the line before it should have brought up
                    self.assertEqual("answers" in turn, before.get("asks", False), f"{path.name} {script['id']} {turn['say']}")
                _, checks = st.evaluate_checks(script, [], {})
                self.assertNotIn("unknown check", str(checks))

    def test_reads_what_radio_answered(self) -> None:
        said = 'Broadcast completed: result=1, data="{"phase":"LISTENING","question":"Tap “Send” in Pine Note?"}"'
        self.assertEqual("LISTENING", st.spoken_command.parse_status(said)["phase"])
        self.assertEqual({}, st.spoken_command.parse_status("Broadcast completed: result=0"))
        self.assertEqual({}, st.spoken_command.parse_status('data="{broken}"'))

    def test_radio_is_done_when_it_rests_or_waits_for_an_answer(self) -> None:
        for status, typed, rests in (
            ({"phase": "LISTENING", "job": False}, False, True),
            ({"phase": "LISTENING", "job": True}, False, False),
            ({"phase": "LISTENING", "job": True, "question": "Send it?"}, False, True),
            ({"phase": "SPEAKING", "job": True, "question": "Send it?"}, False, False),
            ({"phase": "WORKING", "job": True, "question": "Send it?"}, False, False),
            ({"phase": "WORKING", "job": True, "question": "Send it?"}, True, True),
            ({"phase": "SPEAKING", "job": True, "question": "Send it?"}, True, False),
            ({}, False, False),
        ):
            self.assertEqual(rests, st.spoken_command.is_at_rest(status, typed), f"{status} typed={typed}")

    def test_an_answer_is_only_for_the_question_it_belongs_to(self) -> None:
        def fits(question: str | None, *parts: str) -> bool:
            return st.spoken_command.is_expected_question({"question": question}, list(parts))

        self.assertTrue(fits("Reply “hi” to Emma in Pine Note?", "Pine Note", "emma"))
        self.assertFalse(fits("Reply “hi” to Emma in Pine Note?", "Omar"))
        self.assertFalse(fits(None, "Emma"))
        self.assertFalse(fits(None))

    def test_counts_what_else_could_be_answered_without_saying_whose(self) -> None:
        raw = f"""
  NotificationRecord(0x1: pkg={self.PKG} user=UserHandle{{0}} id=501
      actions={{
        [0] "Reply" -> PendingIntent
  NotificationRecord(0x2: pkg=com.private.chat user=UserHandle{{0}} id=1
      actions={{
        [0] "Mark as read" -> PendingIntent
        [1] "Reply" -> PendingIntent
        [2] "Reply all" -> PendingIntent
  NotificationRecord(0x3: pkg=com.private.mail user=UserHandle{{0}} id=2
      actions={{
        [0] "Archive" -> PendingIntent
"""
        self.assertEqual(1, st.spoken_command.others_with_a_reply(raw, self.PKG))
        self.assertEqual(0, st.spoken_command.others_with_a_reply(raw.split("NotificationRecord(0x2")[0], self.PKG))

    def play(self, turns: list[dict], answers: list[dict], others: int = 0) -> tuple[list[str], dict]:
        """Which lines were said, and the result, when Radio answers with [answers]."""
        said: list[str] = []
        session = st.PhoneSession(serial="FAKE")
        session.run_setup = lambda *_a: None  # type: ignore[method-assign]
        session.read_voice_report = lambda: {"state": "off", "turns": []}  # type: ignore[method-assign]
        session.read_real_state = lambda: {}  # type: ignore[method-assign]
        session.others_with_a_reply = lambda: others  # type: ignore[method-assign]
        session.command = mock.Mock()

        def turn(line: str, limit_s: float) -> dict:
            said.append(line)
            return {"heard": line, "reply": "", "reply_status": "finished", "question": None, "tools_called": [], **answers[len(said) - 1]}

        session.command.turn.side_effect = turn
        script = {"id": "x", "name": "x", "status": "ready", "turns": [{"pause_after_s": 0, **t} for t in turns], "verify": []}
        return said, st.run_script(session, script, "v", 1, "command", None, 0)[0]

    def test_starts_only_with_the_right_model_and_with_the_question_before_sending(self) -> None:
        def start(offline: bool, model: str, prefs: str = "") -> tuple[mock.Mock, st.spoken_command.CommandDriver]:
            session = mock.Mock()
            session.shell.side_effect = lambda command, **_k: mock.Mock(stdout=prefs if "cat" in command else f'data="{{"model":"{model}"}}"')
            return session, st.spoken_command.CommandDriver(session, print, typed=True)

        with mock.patch.dict(st.os.environ, {"RADIO_MODEL_SERVICE_URL": "http://127.0.0.1:1234"}), mock.patch.object(st.time, "sleep"):
            session, driver = start(False, "Hosted 1")
            self.assertEqual("Hosted 1", driver.start(offline=False))
            session.reverse.assert_called_once_with(st.spoken_command.SERVICE_PORT, 1234)
            session, driver = start(True, "Phone rules")
            self.assertEqual("Phone rules", driver.start(offline=True))
            session.reverse.assert_called_once_with(st.spoken_command.SERVICE_PORT, None)
            for offline, model, prefs in ((True, "Hosted 1", ""), (False, "Phone rules", ""), (True, "Phone rules", '<boolean name="ask_first" value="false" />')):
                with self.assertRaises(RuntimeError):
                    start(offline, model, prefs)[1].start(offline)

    def test_puts_back_where_a_port_led(self) -> None:
        for before, mac_port, set_to, back in (
            ("", 5, ("tcp:7", "tcp:5"), ("--remove", "tcp:7")),
            ("UsbFfs tcp:7 tcp:9\n", 5, ("tcp:7", "tcp:5"), ("tcp:7", "tcp:9")),
            ("UsbFfs tcp:7 tcp:9\n", None, ("--remove", "tcp:7"), ("tcp:7", "tcp:9")),
            ("UsbFfs tcp:8 tcp:9\n", None, None, None),
        ):
            session = st.PhoneSession(serial="FAKE")
            session.adb = mock.Mock(return_value=subprocess.CompletedProcess([], 0, before, ""))  # type: ignore[method-assign]
            session.reverse(7, mac_port)
            session.cleanup()
            calls = [c.args[1:] for c in session.adb.call_args_list if c.args[0] == "reverse" and c.args[1] != "--list"]
            self.assertEqual([c for c in (set_to, back) if c], calls, before)

    YES = [{"say": "reply on my way", "asks": True}, {"say": "yes", "asks": False, "answers": ["Emma"]}]

    def test_says_yes_only_to_the_question_it_expects(self) -> None:
        said, res = self.play(self.YES, [{"question": "Reply “on my way” to Emma?"}, {}])
        self.assertEqual((["reply on my way", "yes"], "PASS"), (said, res["verdict"]))
        for question in ("Reply “on my way” to Omar?", None):
            said, res = self.play(self.YES, [{"question": question}])
            self.assertEqual((["reply on my way"], "FAIL_DID_WRONG"), (said, res["verdict"]))

    def test_a_question_too_many_fails(self) -> None:
        line = [{"say": "open the clock", "asks": False}]
        self.assertEqual("PASS", self.play(line, [{}])[1]["verdict"])
        self.assertEqual("FAIL_DID_WRONG", self.play(line, [{"question": "Which clock?"}])[1]["verdict"])

    def test_says_nothing_while_a_real_message_could_be_answered(self) -> None:
        said, res = self.play(self.YES, [], others=1)
        self.assertEqual(([], "FAIL_NOT_PROVEN"), (said, res["verdict"]))

    def test_checks_who_got_which_words(self) -> None:
        script = {"verify": [{"check": "replies_sent", "expected": [{"sender": "Emma", "text": "on my way"}]}]}
        for replies, wrong in (
            ([{"sender": "Emma", "text": "On my way."}], False),
            ([{"sender": "Omar", "text": "on my way"}], True),
            ([{"sender": "Emma", "text": "my way"}], True),
            ([{"sender": "Emma", "text": "on my way"}] * 2, True),
            ([], True),
        ):
            self.assertEqual(wrong, st.evaluate_checks(script, [], {"alpha_state": {"replies": replies}})[0], str(replies))

    def test_checks_what_the_screen_shows_and_what_was_not_found(self) -> None:
        script = {"verify": [{"check": "screen_shows", "expected": ["a|b"]}, {"check": "reply_reports_not_found"}]}

        def passed(shown: dict | None, reply: str) -> list[bool]:
            turn = {"index": 1, "reply": reply, "reply_status": "finished"}
            return [c["passed"] for c in st.evaluate_checks(script, [turn], {"screen_shows": shown})[1]]

        asks = {"verify": [{"check": "reply_asks_question"}]}
        for question in ("Pine Note or Pine Notes?", None):
            turn = {"index": 1, "reply": "", "reply_status": "finished", "question": question}
            self.assertEqual(question is None, st.evaluate_checks(asks, [turn], {})[0])
        self.assertEqual([True, True], passed({"a|b": True}, "I couldn't find that in Settings."))
        self.assertEqual([False, False], passed({"a|b": False}, "Tapped Battery."))
        self.assertEqual([False, False], passed(None, ""))


class RestoreTest(unittest.TestCase):
    SNAP = {
        "stay_on": "0",
        "screen_off_timeout": "30000",
        "a11y_services": "null",
        "a11y_enabled": "1",
        "notif_listeners": "a/b",
        "music_volume": 5,
        "verify_adb_installs": "null",
        "mac_initial": {"volume": 15, "muted": False},
    }

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.file = Path(tmp.name) / "active-restore.json"
        self.file.write_text(json.dumps(self.SNAP), encoding="utf-8")
        for patch in (
            mock.patch.object(st, "RESTORE_FILE", self.file),
            mock.patch.object(st, "set_mac_volume", return_value=True),
            mock.patch.object(st.signal, "signal"),
        ):
            patch.start()
            self.addCleanup(patch.stop)

    def clean(self, shell) -> list[str]:
        session = st.PhoneSession(serial="FAKE", mac_initial=self.SNAP["mac_initial"], phone_snapshot=dict(self.SNAP))
        session.shell = shell  # type: ignore[method-assign]
        return session.cleanup()

    @staticmethod
    def phone(broken: str = "") -> object:
        """Runs the real batch in sh, with stand-ins for the phone's commands. `broken` names a key that fails."""

        def shell(command: str, timeout: float = 15.0) -> subprocess.CompletedProcess[str]:
            fakes = "dumpsys() { :; }; am() { :; }; pm() { return 1; }; input() { :; }; svc() { :; }; cmd() { :; }; "
            fakes += f'settings() {{ [ "$3" != "{broken}" ]; }}; '
            return subprocess.run(["sh", "-c", fakes + command], capture_output=True, text=True, timeout=10, check=False)

        return shell

    def test_snapshot_goes_only_when_all_is_restored(self) -> None:
        self.assertEqual([], self.clean(self.phone()))
        self.assertFalse(self.file.exists())

    def test_one_failed_setting_keeps_the_snapshot(self) -> None:
        self.assertEqual(["screen_off_timeout"], self.clean(self.phone(broken="screen_off_timeout")))
        kept = json.loads(self.file.read_text(encoding="utf-8"))
        self.assertEqual("30000", kept["screen_off_timeout"])
        self.assertEqual({}, kept["mac_initial"])  # the Mac is back, so a retry leaves its volume alone

    def test_lost_phone_keeps_the_snapshot(self) -> None:
        def gone(*_a: object, **_k: object) -> None:
            raise RuntimeError("adb shell timed out")

        failed = self.clean(gone)
        self.assertLessEqual({*st.SAVED_SETTINGS, "music_volume"}, set(failed))
        self.assertTrue(self.file.exists())

    def test_leftovers_are_reported(self) -> None:
        def shell(command: str, timeout: float = 15.0) -> subprocess.CompletedProcess[str]:
            fakes = "dumpsys() { echo ServiceRecord; }; pm() { :; }; settings() { :; }; am() { :; }; input() { :; }; cmd() { :; }; "
            return subprocess.run(["sh", "-c", fakes + command], capture_output=True, text=True, timeout=10, check=False)

        self.assertEqual(["test_apps", "voice_stopped"], self.clean(shell))
        self.assertFalse(self.file.exists())

    def test_unreadable_setting_stops_the_run_before_it_changes_anything(self) -> None:
        self.file.unlink()
        for rc, out in ((1, "0\n"), (0, "")):
            session = st.PhoneSession(serial="FAKE", mac_initial={})
            session.get_music_volume = lambda: 5  # type: ignore[method-assign]
            session.shell = lambda command, timeout=0: subprocess.CompletedProcess(  # type: ignore[method-assign]
                [], *((rc, out) if "accessibility_services" in command else (0, "1\n")), ""
            )
            with self.assertRaisesRegex(RuntimeError, "a11y_services"):
                session.snapshot()
            self.assertEqual({}, session.phone_snapshot)
            self.assertFalse(self.file.exists())

    def test_an_empty_list_of_services_is_a_real_value(self) -> None:
        session = st.PhoneSession(serial="FAKE", mac_initial={})
        session.get_music_volume = lambda: 5  # type: ignore[method-assign]
        session.shell = lambda command, timeout=0: subprocess.CompletedProcess(  # type: ignore[method-assign]
            [], 0, "\n" if "accessibility_services" in command else "1\n", ""
        )
        session.snapshot()
        self.assertIn(("a11y_services", "settings put secure enabled_accessibility_services ''"), session.restore_commands())

    def test_damaged_snapshot_is_not_restored(self) -> None:
        for text in ("{", "[]", json.dumps({**self.SNAP, "a11y_services": None}), json.dumps({**self.SNAP, "stay_on": ""})):
            self.file.write_text(text, encoding="utf-8")
            with mock.patch.object(st, "find_s10_serial") as find:
                self.assertEqual(1, st.restore_from_snapshot_file())
            find.assert_not_called()
            self.assertTrue(self.file.exists())

    def test_restore_takes_the_phone_lock(self) -> None:
        with (
            mock.patch.dict(st.os.environ),
            mock.patch.object(st.os, "execv", side_effect=SystemExit(0)) as become,
            mock.patch.object(st, "restore_from_snapshot_file") as restore,
        ):
            st.os.environ.pop("RADIO_PHONE_LOCK_HELD", None)
            with self.assertRaises(SystemExit):
                st.main(["--restore"])
        restore.assert_not_called()
        self.assertEqual(str(st.WITH_PHONE), become.call_args.args[0])

    def test_new_run_stops_if_the_last_one_cannot_be_restored(self) -> None:
        with (
            mock.patch.object(st, "restore_from_snapshot_file", return_value=1),
            mock.patch.object(st, "find_s10_serial") as find,
        ):
            self.assertEqual(2, st.main(["--no-lock"]))
        find.assert_not_called()


FAKE_ADB = r"""#!/bin/sh
# A pretend S10. Its settings are files in $FAKE_PHONE. Runs the shell commands the runner sends, with stand-ins.
[ "$1" = devices ] && { echo List; echo "FAKE device model:SM_G973W"; exit 0; }
shift 2
[ -e "$FAKE_PHONE/lost" ] && { echo "error: device 'FAKE' not found" >&2; exit 1; }
case "$1" in
    push) exit 0 ;;
    logcat) [ "$2" = -c ] || echo "mic open"; exit 0 ;;
esac
shift
settings() {
    f="$FAKE_PHONE/$2.$3"
    case "$1" in
        get) cat "$f" 2>/dev/null || echo null ;;
        put) printf '%s\n' "$4" >"$f" ;;
        delete) rm -f "$f" ;;
    esac
}
svc() { settings put global stay_on_while_plugged_in 7; }
cmd() {
    case "$*" in
        *--get*) echo "volume is $(cat "$FAKE_PHONE/volume")" ;;
        *--set*) echo "$4" >"$FAKE_PHONE/volume" ;;
        *resolve*) echo com.android.deskclock/.X ;;
    esac
}
getprop() { [ "$1" = ro.product.model ] && echo SM-G973W || echo HW; }
pm() {
    case "$1" in
        install) echo Success; touch "$FAKE_PHONE/apps" ;;
        uninstall) sleep 3; rm -f "$FAKE_PHONE/apps" ;;
        path) [ -e "$FAKE_PHONE/apps" ] ;;
    esac
}
dumpsys() {
    case "$1" in
        power) echo mWakefulness=Awake ;;
        accessibility) echo "bound services: $(settings get secure enabled_accessibility_services)" ;;
        activity) [ "$2" = activities ] && echo "topResumedActivity=x com.sec.android.app.launcher/.X" ;;
        battery) echo "  level: 87" ;;
    esac
}
am() { :; }; input() { :; }; wm() { :; }; run() { :; }
eval "$(printf '%s' "$*" | sed 's/run-as/run/g')"
"""


class StoppedRunTest(unittest.TestCase):
    """The real runner under the real with-phone.sh, with a pretend phone, Mac speaker and lock host. No sound."""

    SETTINGS = {
        "global.stay_on_while_plugged_in": "0",
        "system.screen_off_timeout": "30000",
        "secure.enabled_accessibility_services": "a/b",
        "secure.accessibility_enabled": "1",
        "secure.enabled_notification_listeners": "c/d",
        "volume": "5",
    }

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.phone = self.home / "phone"
        self.phone.mkdir()
        for name, value in self.SETTINGS.items():
            (self.phone / name).write_text(value + "\n", encoding="utf-8")
        tools = self.home / "bin"
        tools.mkdir()
        fakes = {
            "adb": FAKE_ADB,
            "ssh": "#!/bin/sh\necho locked\ncat >/dev/null\ntouch \"$FAKE_PHONE/../unlocked\"\n",
            "say": "#!/bin/sh\ntouch \"$FAKE_PHONE/../speaking\"\nexec sleep 14\n",
            "osascript": "#!/bin/sh\ncase \"$2\" in *'output volume of'*) echo 15;; *'muted of'*) echo false;; "
            "*) echo \"$2\" >>\"$FAKE_PHONE/../mac\";; esac\n",
        }
        for name, text in fakes.items():
            (tools / name).write_text(text, encoding="utf-8")
            (tools / name).chmod(0o755)
        (self.home / "x.apk").touch()
        self.env = {
            **{k: v for k, v in st.os.environ.items() if k not in ("ANDROID_SERIAL", "RADIO_PHONE_LOCK_HELD")},
            "PATH": f"{tools}:{st.os.environ['PATH']}",
            "HOME": str(self.home),
            "FAKE_PHONE": str(self.phone),
        }

    def launch(self) -> subprocess.Popen[str]:
        apk = str(self.home / "x.apk")
        run = subprocess.Popen(
            [sys.executable, str(RUNNER_PATH), "--scripts", "1,4", "--mac-volume", "70", "--phone-volume", "9",
             "--alpha-apk", apk, "--beta-apk", apk, "--report", str(self.home / "report.json")],
            env=self.env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True,
        )  # fmt: skip
        self.addCleanup(run.stdout.close)
        self.addCleanup(lambda: run.poll() is None and st.os.killpg(run.pid, st.signal.SIGKILL))
        return run

    def start(self) -> subprocess.Popen[str]:
        run = self.launch()
        for _ in range(300):
            if (self.home / "speaking").exists() or run.poll() is not None:
                break
            time.sleep(0.1)
        self.assertTrue((self.home / "speaking").exists(), "never got as far as speaking")
        self.assertNotEqual("0", self.setting("global.stay_on_while_plugged_in"))
        return run

    def setting(self, name: str) -> str:
        return (self.phone / name).read_text(encoding="utf-8").strip()

    def assert_all_back(self) -> None:
        self.assertEqual(self.SETTINGS, {name: self.setting(name) for name in self.SETTINGS})
        self.assertFalse((self.phone / "apps").exists(), "test apps left on the phone")
        self.assertIn("output volume 15", (self.home / "mac").read_text(encoding="utf-8").splitlines()[-1])
        self.assertFalse((self.home / ".cache/cockpit-radio/spoken-tests/active-restore.json").exists())
        self.assertTrue((self.home / "unlocked").exists(), "lock still held")

    def test_a_stopped_run_puts_everything_back(self) -> None:
        # To the wrapper alone, as `kill` does, and to everything in the terminal, as Ctrl-C and closing it do.
        for sig, whole_group in ((st.signal.SIGTERM, False), (st.signal.SIGINT, True), (st.signal.SIGHUP, True)):
            with self.subTest(sig=sig.name):
                self.setUp()
                run = self.start()
                (st.os.killpg if whole_group else st.os.kill)(run.pid, sig)
                if whole_group:
                    time.sleep(1)
                    st.os.killpg(run.pid, sig)  # an impatient second one
                run.communicate(timeout=40)
                self.assertEqual(128 + sig, run.returncode)
                self.assert_all_back()
                verdicts = {r["id"]: r["verdict"] for r in self.report()["results"]}
                self.assertEqual({"01": "NOT_RUN", "04": "NOT_RUN"}, verdicts)

    def report(self) -> dict:
        return json.loads((self.home / "report.json").read_text(encoding="utf-8"))

    def test_stopping_during_the_restore_of_an_earlier_run_starts_nothing(self) -> None:
        saved = self.home / ".cache/cockpit-radio/spoken-tests/active-restore.json"
        saved.parent.mkdir(parents=True)
        saved.write_text(json.dumps(RestoreTest.SNAP), encoding="utf-8")
        (self.phone / "apps").touch()  # their removal takes 3 s here
        run = self.launch()
        time.sleep(2)
        st.os.killpg(run.pid, st.signal.SIGINT)
        run.communicate(timeout=40)
        self.assertEqual(130, run.returncode)
        self.assertFalse(saved.exists(), "the restore was cut short")
        self.assertFalse((self.home / "speaking").exists(), "the run carried on")

    def test_a_phone_lost_mid_run_is_reported_and_restored_later(self) -> None:
        run = self.start()
        (self.phone / "lost").touch()
        out = run.communicate(timeout=60)[0]
        self.assertNotIn("Traceback", out)
        self.assertNotEqual(0, run.returncode)
        self.assertNotIn("FAIL_DID_WRONG", out)
        self.assertEqual(["01", "04"], sorted(r["id"] for r in self.report()["results"]))
        (self.phone / "lost").unlink()
        again = subprocess.run(
            [sys.executable, str(RUNNER_PATH), "--restore"], env=self.env, capture_output=True, text=True, timeout=60, check=False
        )
        self.assertEqual(0, again.returncode, again.stderr)
        self.assertEqual(self.SETTINGS, {name: self.setting(name) for name in self.SETTINGS})


if __name__ == "__main__":
    unittest.main()
