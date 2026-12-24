#!/usr/bin/env python3
"""Unit tests for pure logic inside tools/spoken-tests.py (no phone required)."""

from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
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
        self.assertEqual(ready, {"01", "02", "03", "10"})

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

    def test_unreadable_app_state_is_not_proof(self) -> None:
        script = {"verify": [{"check": "test_app_not_opened", "target": "pine_note"}]}
        self.assertTrue(st.evaluate_checks(script, [], {"alpha_state": {"unreadable": True}})[0])
        self.assertFalse(st.evaluate_checks(script, [], {"alpha_state": {"openCount": 0}})[0])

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
            fakes = "am() { :; }; pm() { return 1; }; input() { :; }; svc() { :; }; cmd() { :; }; "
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

        self.assertEqual(7, len(self.clean(gone)))
        self.assertTrue(self.file.exists())

    def test_restore_takes_the_phone_lock(self) -> None:
        with (
            mock.patch.dict(st.os.environ),
            mock.patch.object(st.subprocess, "run", return_value=mock.Mock(returncode=0)) as run,
            mock.patch.object(st, "restore_from_snapshot_file") as restore,
        ):
            st.os.environ.pop("RADIO_PHONE_LOCK_HELD", None)
            self.assertEqual(0, st.main(["--restore"]))
        restore.assert_not_called()
        self.assertEqual(str(st.WITH_PHONE), run.call_args.args[0][0])

    def test_new_run_stops_if_the_last_one_cannot_be_restored(self) -> None:
        with (
            mock.patch.object(st, "restore_from_snapshot_file", return_value=1),
            mock.patch.object(st, "find_s10_serial") as find,
        ):
            self.assertEqual(2, st.main(["--no-lock"]))
        find.assert_not_called()


if __name__ == "__main__":
    unittest.main()
