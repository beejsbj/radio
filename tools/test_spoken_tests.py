#!/usr/bin/env python3
"""Unit tests for pure logic inside tools/spoken-tests.py (no phone required)."""

from __future__ import annotations

import importlib.util
import sys
import unittest
from pathlib import Path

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
            [{"reply": "Typed: blue river lantern seven. Not sent."}],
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
            [{"reply": "Your battery is at 87 percent."}],
            {"battery_percent": 87},
        )
        self.assertFalse(did_wrong)
        did_wrong, _ = st.evaluate_checks(
            script,
            [{"reply": "Your battery is at 50 percent."}],
            {"battery_percent": 87},
        )
        self.assertTrue(did_wrong)


if __name__ == "__main__":
    unittest.main()
