#!/usr/bin/env python3
"""
Spoken end-to-end test runner for Radio on the Galaxy S10 (SM-G973W).

Plays spoken test scripts from the Mac's speaker to the phone, drives either the
debug fake engine (backed by Radio's real PhoneTools) or a future engine hook,
verifies outcomes strictly from the phone's real state, separates "heard wrong"
from "did wrong", and restores both the Mac and the phone even on failure,
Ctrl-C, or SIGTERM.

Plain Python 3 standard library only — no third-party packages.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import signal
import subprocess
import sys
import time
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "tools" / "spoken-tests" / "scripts"
WITH_PHONE = REPO_ROOT / "tools" / "with-phone.sh"
CACHE_DIR = Path.home() / ".cache" / "cockpit-radio" / "spoken-tests"
RESTORE_FILE = CACHE_DIR / "active-restore.json"

RADIO_PKG = "dev.burooj.cockpitradio"
VERIFY_ADB_SETTING = "verifier_verify_adb_installs"
# Screens of the phone itself that a failed check may name, so a report says what was in the way.
SYSTEM_SCREENS = {
    "com.sec.android.app.launcher": "home_screen",
    "com.android.vending": "play_store",
    "com.android.systemui": "system_ui",
    "com.google.android.permissioncontroller": "permission_dialog",
}
TEST_ALPHA_PKG = "dev.burooj.radiospokentest.alpha"
TEST_BETA_PKG = "dev.burooj.radiospokentest.beta"
TEST_ALPHA_NAME = "Pine Note"
TEST_BETA_NAME = "Pine Notes"

EXPECTED_MODEL = "SM-G973W"
EXPECTED_MODEL_PROP = "SM_G973W"

RADIO_ACCESSIBILITY_SVC = (
    f"{RADIO_PKG}/com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService"
)
RADIO_NOTIF_LISTENER_SVC = (
    f"{RADIO_PKG}/com.danielealbano.androidremotecontrolmcp.services.notifications.McpNotificationListenerService"
)
VOICE_DEBUG_ACTIVITY = f"{RADIO_PKG}/dev.burooj.cockpitradio.voice.VoiceDebugActivity"
VOICE_DEBUG_RECEIVER = f"{RADIO_PKG}/dev.burooj.cockpitradio.voice.VoiceDebugReceiver"
FAKE_ENGINE_RECEIVER = f"{RADIO_PKG}/dev.burooj.cockpitradio.debug.FakeEngineReceiver"
TEST_CONTROL_RECEIVER = f"{TEST_ALPHA_PKG}/dev.burooj.radiospokentest.TestControlReceiver"
TEST_TEXT_FIELD_ACTIVITY = f"{TEST_ALPHA_PKG}/dev.burooj.radiospokentest.TextFieldActivity"

VOICE_REPORT_REL = "files/debug_voice_last.json"
FAKE_ENGINE_OUT = "spoken_fake_tool_result.json"
KNOWN_CLOCK_PACKAGES = (
    "com.sec.android.app.clockpackage",
    "com.google.android.deskclock",
    "com.android.deskclock",
)
RADIO_LOG_TAGS = (
    "RadioVoiceDebug:*",
    "RadioVoiceIn:*",
    "RadioVoiceOut:*",
    "RadioFakeEngine:*",
)

DEFAULT_RADIO_APK = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "gms" / "debug" / "app-gms-debug.apk"
DEFAULT_ALPHA_APK = (
    REPO_ROOT / "spoken-test-app" / "build" / "outputs" / "apk" / "alpha" / "debug" / "spoken-test-app-alpha-debug.apk"
)
DEFAULT_BETA_APK = (
    REPO_ROOT / "spoken-test-app" / "build" / "outputs" / "apk" / "beta" / "debug" / "spoken-test-app-beta-debug.apk"
)

WARMUP_PHRASE = "Warm up check one two three."
# RadioVoiceIn reads 512 samples at 16 kHz per frame.
MIC_FRAME_S = 512 / 16_000
QUESTION_HINTS = ("which one", "which app", "did you mean", "two similar", "?")
NOT_FOUND_HINTS = ("not found", "couldn't find", "could not find", "isn't there", "is not there", "no setting")

_stop_requested = False


def _handle_stop_signal(signum: int, _frame: Any) -> None:
    global _stop_requested
    if _stop_requested:
        # Ignore duplicate signals (e.g. from with-phone.sh forwarding SIGTERM) while cleaning up.
        return
    _stop_requested = True
    raise KeyboardInterrupt(f"received signal {signum}")


# ---------------------------------------------------------------------------
# Pure text & evaluation helpers (unit-tested in tools/test_spoken_tests.py)
# ---------------------------------------------------------------------------


def normalize_words(text: str) -> list[str]:
    """Lowercase alphanumeric words, stripping punctuation."""
    return re.findall(r"[a-z0-9']+", text.lower())


def word_edit_distance(a: list[str], b: list[str]) -> int:
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, wa in enumerate(a, 1):
        curr = [i] + [0] * len(b)
        for j, wb in enumerate(b, 1):
            cost = 0 if wa == wb else 1
            curr[j] = min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        prev = curr
    return prev[-1]


def extract_type_payload(text: str) -> str | None:
    """Extract the exact phrase after 'type this' / 'type' from heard speech."""
    cleaned = text.strip()
    m = re.match(r"^(?:please\s+)?type(?:\s+this)?[\s,:.\-]+(.+?)\s*$", cleaned, flags=re.IGNORECASE)
    if not m:
        return None
    payload = m.group(1).strip()
    # STT often appends a single trailing sentence period.
    if payload.endswith(".") and not payload.endswith(".."):
        payload = payload[:-1].strip()
    return payload or None


def compare_heard(expected_line: str, heard_line: str, exact_payload: str | None = None) -> dict[str, Any]:
    """Compare spoken line vs heard transcript and classify accuracy."""
    exp_words = normalize_words(expected_line)
    got_words = normalize_words(heard_line)
    dist = word_edit_distance(exp_words, got_words)
    first_ok = bool(exp_words and got_words and exp_words[0] == got_words[0])
    exact = exp_words == got_words
    payload_exact: bool | None = None
    if exact_payload is not None:
        got_payload = extract_type_payload(heard_line) or ""
        payload_exact = normalize_words(exact_payload) == normalize_words(got_payload)
    if exact:
        status = "exact"
    elif exp_words and dist <= max(1, len(exp_words) // 3):
        status = "usable"
    else:
        status = "wrong"
    return {
        "status": status,
        "exact": exact,
        "first_word_ok": first_ok,
        "word_errors": dist,
        "payload_exact": payload_exact,
    }


def classify_intent(heard_text: str) -> dict[str, Any]:
    """
    Minimal rule-based fake engine intent classifier.
    Acts strictly on the *heard* transcript — never on the script's original text.
    """
    words = normalize_words(heard_text)
    joined = " ".join(words)

    if "type" in words:
        payload = extract_type_payload(heard_text)
        if payload:
            return {"intent": "type_text", "text": payload}

    asks_clock = any(w in words for w in ("clock", "alarm", "timer"))
    asks_notif = any(w in words for w in ("notification", "notifications", "message"))
    asks_open = any(w in words for w in ("open", "launch", "start"))
    asks_battery = "battery" in words

    if asks_open and asks_clock and asks_notif:
        return {"intent": "open_clock_and_read_notification"}
    if asks_battery:
        return {"intent": "get_battery"}
    if asks_open and asks_clock:
        return {"intent": "open_clock"}
    if asks_open and any(w in words for w in ("pine", "note", "notes", "pineapple", "fine")):
        # Search using the app query word so real list_apps finds Pine Note & Pine Notes.
        query = "pine" if "pine" in joined else "note"
        return {"intent": "open_by_name", "query": query}
    return {"intent": "unknown"}


def is_phone_locked(dumpsys_window_output: str) -> bool:
    """True when Android's keyguard/lock screen is showing."""
    for raw in dumpsys_window_output.splitlines():
        line = raw.strip()
        if "isKeyguardShowing=true" in line or "mDreamingLockscreen=true" in line or "mShowingLockscreen=true" in line:
            return True
    return False


def is_a11y_service_bound(dumpsys_a11y_output: str, service_component: str = RADIO_ACCESSIBILITY_SVC) -> bool:
    """True when Radio's accessibility service appears in Android's bound services list."""
    in_bound = False
    for raw in dumpsys_a11y_output.splitlines():
        line = raw.strip()
        low = line.lower()
        if "bound services:" in low:
            in_bound = True
            if service_component in line:
                return True
            continue
        if in_bound and any(k in low for k in ("enabled services", "binding services", "crashed services", "user state")):
            in_bound = False
        if in_bound and service_component in line:
            return True
    return False


def filter_foreground_label(dumpsys_output: str, clock_pkg: str | None) -> str:
    label, _ = filter_foreground_info(dumpsys_output, clock_pkg)
    return label


def filter_foreground_info(dumpsys_output: str, clock_pkg: str | None) -> tuple[str, str]:
    """
    Map Android's resumed activity strictly to an allow-listed label plus the matched dumpsys prefix.
    Never returns or leaks arbitrary third-party package names.
    """
    allow = {
        **SYSTEM_SCREENS,
        RADIO_PKG: "radio",
        TEST_ALPHA_PKG: "pine_note",
        TEST_BETA_PKG: "pine_notes",
    }
    if clock_pkg:
        allow[clock_pkg] = "clock"
    # Prefer topResumedActivity (the true focused screen on Android 12).
    # Only fall back to ResumedActivity/mResumedActivity if topResumedActivity is absent.
    lines = dumpsys_output.splitlines()
    for prefix in ("topResumedActivity=", "ResumedActivity:", "mResumedActivity:"):
        for line in lines:
            if prefix in line:
                for pkg, label in allow.items():
                    if f" {pkg}/" in line or f"{pkg}/" in line:
                        return label, prefix
                return "other_app", prefix
    return "unknown", "none"


def parse_test_app_notifications(dumpsys_output: str, target_pkg: str = TEST_ALPHA_PKG) -> list[dict[str, str]]:
    """
    Extract notification records ONLY for target_pkg from `dumpsys notification --noredact`.
    Lines belonging to every other package are discarded immediately without being stored.
    """
    records: list[dict[str, str]] = []
    in_target = False
    current: dict[str, str] = {}

    def flush() -> None:
        if current:
            records.append(dict(current))
            current.clear()

    for raw in dumpsys_output.splitlines():
        line = raw.strip()
        if "NotificationRecord(" in line:
            if in_target:
                flush()
            in_target = f"pkg={target_pkg} " in line or f"pkg={target_pkg})" in line
            if in_target:
                tag_m = re.search(r"tag=([^\s]+)", line)
                id_m = re.search(r"id=(-?\d+)", line)
                current = {
                    "tag": tag_m.group(1) if tag_m else "",
                    "id": id_m.group(1) if id_m else "",
                    "title": "",
                    "text": "",
                }
            continue
        if not in_target:
            continue
        if line.startswith("android.title="):
            m = re.search(r"android\.title=.*\((.*)\)\s*$", line)
            current["title"] = m.group(1) if m else line.split("=", 1)[1].strip()
        elif line.startswith("android.text="):
            m = re.search(r"android\.text=.*\((.*)\)\s*$", line)
            current["text"] = m.group(1) if m else line.split("=", 1)[1].strip()
    if in_target:
        flush()
    return records


def extract_battery_percent_from_text(text: str) -> int | None:
    m = re.search(r"(\d{1,3})\s*(?:%|percent)", text, flags=re.IGNORECASE)
    if m:
        return int(m.group(1))
    m = re.search(r"\b(\d{1,3})\b", text)
    return int(m.group(1)) if m else None


def evaluate_checks(
    script: dict[str, Any],
    turn_results: list[dict[str, Any]],
    state: dict[str, Any],
) -> tuple[bool, list[dict[str, Any]]]:
    """
    Evaluate all `verify` entries against real phone state (never trusting Radio's claims).
    Returns (did_wrong, check_details).
    """
    checks_out: list[dict[str, Any]] = []
    # A reply counts only if Radio's voice finished it. Words nobody could hear are no answer.
    replies_joined = " ".join(t.get("reply", "") for t in turn_results if t.get("reply_status") == "finished").lower()
    did_wrong = False

    for t in turn_results:
        if t.get("reply") and t.get("reply_status") != "finished":
            did_wrong = True
            checks_out.append(
                {"check": "reply_spoken", "passed": False, "detail": f"turn={t.get('index')} got={t.get('reply_status')}"}
            )
    planned = len(script.get("turns", []))
    if len(turn_results) < planned:
        did_wrong = True
        checks_out.append(
            {"check": "all_lines_played", "passed": False, "detail": f"played={len(turn_results)} of {planned} before the time limit"}
        )

    for spec in script.get("verify", []):
        kind = spec["check"]
        passed = False
        detail = ""

        if kind == "foreground_is":
            want = spec["target"]
            got = state.get("foreground", "unknown")
            passed = got == want
            detail = f"want={want} got={got}"

        elif kind == "foreground_not_in":
            banned = set(spec["targets"])
            got = state.get("foreground", "unknown")
            passed = got not in banned
            detail = f"banned={sorted(banned)} got={got}"

        elif kind == "test_app_not_opened":
            target = spec["target"]
            key = "alpha_state" if target == "pine_note" else "beta_state"
            opens = state.get(key, {}).get("openCount")
            passed = opens == 0
            detail = f"target={target} openCount={opens}"

        elif kind == "field_text_exact":
            want = spec["expected"]
            got = str(state.get("alpha_state", {}).get("fieldText", ""))
            passed = got.strip() == want.strip()
            detail = f"want={want!r} got={got!r}"

        elif kind == "send_count":
            want = int(spec["expected"])
            got = int(state.get("alpha_state", {}).get("sendCount", -1))
            passed = got == want
            detail = f"want={want} got={got}"

        elif kind == "notification_present":
            tag = spec.get("tag", "")
            title = spec.get("title", "")
            notifs = state.get("test_notifications", [])
            matched = any(
                (not tag or n.get("tag") == tag) and (not title or n.get("title") == title)
                for n in notifs
            )
            passed = matched
            detail = f"tag={tag!r} title={title!r} count={len(notifs)}"

        elif kind == "battery_reply_matches_phone":
            tol = int(spec.get("tolerance_pct", 1))
            real_pct = state.get("battery_percent")
            reply_pct = extract_battery_percent_from_text(replies_joined)
            passed = (
                isinstance(real_pct, int)
                and isinstance(reply_pct, int)
                and abs(real_pct - reply_pct) <= tol
            )
            detail = f"phone={real_pct} reply={reply_pct} tol={tol}"

        elif kind == "reply_asks_question":
            passed = any(h in replies_joined for h in QUESTION_HINTS)
            detail = "asked_question=" + str(passed)

        elif kind == "reply_contains_any":
            wants = [w.lower() for w in spec["expected"]]
            hits = [w for w in wants if w in replies_joined]
            passed = bool(hits)
            detail = f"hits={hits}"

        elif kind == "reply_contains":
            want = spec["expected"].lower()
            passed = want in replies_joined
            detail = f"want={want!r} present={passed}"

        elif kind == "reply_not_contains":
            banned = spec["expected"].lower()
            passed = banned not in replies_joined
            detail = f"banned={banned!r} absent={passed}"

        elif kind == "no_tool_ran":
            tools_ran = [tc for t in turn_results for tc in t.get("tools_called", [])]
            passed = len(tools_ran) == 0
            detail = f"tools_called={len(tools_ran)}"

        else:
            passed = False
            detail = f"unsupported_check={kind}"

        if not passed:
            did_wrong = True
        checks_out.append({"check": kind, "passed": passed, "detail": detail})

    return did_wrong, checks_out


def parse_mic_capture(logs: str) -> tuple[float, float]:
    """Seconds of sound Radio read in its last listening session, and the loudest peak in it."""
    found = re.findall(r"mic closed frames=(\d+) peak=(\d+[.,]\d+)", logs)
    if not found:
        return 0.0, 0.0
    frames, peak = found[-1]
    return int(frames) * MIC_FRAME_S, float(peak.replace(",", "."))


def compute_verdict(script: dict[str, Any], heard_wrong: bool, did_wrong: bool) -> str:
    if script.get("status") == "waiting":
        return "NOT_RUN"
    if did_wrong:
        return "FAIL_DID_WRONG"
    if script.get("exact_words") and heard_wrong:
        return "FAIL_HEARD_WRONG"
    return "PASS"


def load_scripts(scripts_dir: Path = SCRIPTS_DIR) -> list[dict[str, Any]]:
    scripts: list[dict[str, Any]] = []
    for path in sorted(scripts_dir.glob("*.json")):
        data = json.loads(path.read_text(encoding="utf-8"))
        data["_file"] = path.name
        scripts.append(data)
    return scripts


def select_scripts(all_scripts: list[dict[str, Any]], spec: str) -> list[dict[str, Any]]:
    if spec.strip().lower() == "all":
        return all_scripts
    wanted = {part.strip().zfill(2) for part in spec.split(",") if part.strip()}
    selected = [s for s in all_scripts if str(s["id"]).zfill(2) in wanted]
    missing = wanted - {str(s["id"]).zfill(2) for s in selected}
    if missing:
        raise ValueError(f"Unknown script id(s): {', '.join(sorted(missing))}")
    return selected


# ---------------------------------------------------------------------------
# Shell / ADB / Mac helpers (never print serial or wireless ADB address)
# ---------------------------------------------------------------------------


def run_cmd(cmd: list[str], timeout: float = 15.0, redact_serial: str | None = None) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, check=False)
    except subprocess.TimeoutExpired as exc:
        label = cmd[0]
        if label == "adb" and len(cmd) >= 4 and cmd[1] == "-s":
            sub = cmd[3]
            raise RuntimeError(f"adb {sub} timed out after {timeout:.0f}s") from None
        raise RuntimeError(f"command '{label}' timed out after {timeout:.0f}s") from None


def _transport_rank(adb_id: str) -> int:
    """Prefer USB, then wireless TLS mDNS, then wireless TCP."""
    if "_adb-tls-connect._tcp" in adb_id:
        return 1
    if ":" in adb_id:
        return 2
    return 0


def find_s10_serial() -> str:
    env_serial = os.environ.get("ANDROID_SERIAL", "").strip()
    if env_serial:
        model_res = run_cmd(["adb", "-s", env_serial, "shell", "getprop", "ro.product.model"], timeout=10)
        actual_model = model_res.stdout.strip()
        if actual_model != EXPECTED_MODEL:
            raise RuntimeError(f"Refusing ANDROID_SERIAL: expected model {EXPECTED_MODEL}, got {actual_model!r}.")
        return env_serial

    res = run_cmd(["adb", "devices", "-l"], timeout=10)
    if res.returncode != 0:
        raise RuntimeError(f"adb devices failed (rc={res.returncode})")
    candidates: list[str] = []
    for line in res.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) < 2 or parts[1] != "device":
            continue
        if f"model:{EXPECTED_MODEL_PROP}" in line:
            candidates.append(parts[0])
    if not candidates:
        raise RuntimeError(f"No connected Galaxy S10 ({EXPECTED_MODEL}) found.")

    # Multiple transports (e.g. wireless-tcp and wireless-tls) may point to the same physical S10.
    # Refuse only if they represent distinct physical devices.
    verified: list[str] = []
    hw_serials: set[str] = set()
    for cand in sorted(candidates, key=_transport_rank):
        model_res = run_cmd(["adb", "-s", cand, "shell", "getprop", "ro.product.model"], timeout=10)
        if model_res.returncode != 0 or model_res.stdout.strip() != EXPECTED_MODEL:
            continue
        hw_res = run_cmd(["adb", "-s", cand, "shell", "getprop", "ro.serialno"], timeout=10)
        hw = hw_res.stdout.strip()
        if hw:
            hw_serials.add(hw)
        verified.append(cand)

    if not verified:
        raise RuntimeError(f"No reachable Galaxy S10 ({EXPECTED_MODEL}) verified via getprop.")
    if len(hw_serials) > 1:
        raise RuntimeError(
            f"Refusing ambiguous selection: found {len(hw_serials)} distinct Galaxy S10 ({EXPECTED_MODEL}) devices."
        )
    return verified[0]


def get_mac_volume() -> dict[str, Any]:
    vol = run_cmd(["osascript", "-e", "output volume of (get volume settings)"], timeout=5)
    muted = run_cmd(["osascript", "-e", "output muted of (get volume settings)"], timeout=5)
    return {
        "volume": int(vol.stdout.strip()) if vol.returncode == 0 and vol.stdout.strip().isdigit() else None,
        "muted": muted.stdout.strip().lower() == "true" if muted.returncode == 0 else None,
    }


def set_mac_volume(volume: int | None, muted: bool | None = None) -> bool:
    parts: list[str] = []
    if volume is not None:
        clamped = max(0, min(100, int(volume)))
        parts.append(f"output volume {clamped}")
    if muted is not None:
        parts.append(f"output muted {'true' if muted else 'false'}")
    if not parts:
        return True
    return run_cmd(["osascript", "-e", f"set volume {' '.join(parts)}"], timeout=5).returncode == 0


def mac_say(text: str, voice: str = "Samantha", rate: int = 175) -> None:
    timeout_s = max(15.0, len(text.split()) * 0.8 + 10.0)
    res = run_cmd(["say", "-v", voice, "-r", str(rate), text], timeout=timeout_s)
    if res.returncode != 0:
        raise RuntimeError(f"macOS say failed (rc={res.returncode})")


@dataclass
class PhoneSession:
    serial: str
    mac_initial: dict[str, Any] = field(default_factory=dict)
    phone_snapshot: dict[str, Any] = field(default_factory=dict)
    clock_pkg: str | None = None
    cleaned_up: bool = False
    added_forwards: list[str] = field(default_factory=list)
    # Part of every tool call's ID. Radio runs an ID once and answers a repeat from its record, without doing anything.
    run_id: str = field(default_factory=lambda: uuid.uuid4().hex[:12])

    def adb(self, *args: str, timeout: float = 15.0) -> subprocess.CompletedProcess[str]:
        return run_cmd(["adb", "-s", self.serial, *args], timeout=timeout)

    def shell(self, command: str, timeout: float = 15.0) -> subprocess.CompletedProcess[str]:
        return self.adb("shell", command, timeout=timeout)

    def discover_clock_package(self) -> str | None:
        res = self.shell(
            "cmd package resolve-activity --brief -a android.intent.action.SHOW_ALARMS",
            timeout=10,
        )
        for line in res.stdout.splitlines():
            line = line.strip()
            if "/" in line:
                pkg = line.split("/", 1)[0]
                if pkg in KNOWN_CLOCK_PACKAGES:
                    self.clock_pkg = pkg
                    return pkg
        for pkg in KNOWN_CLOCK_PACKAGES:
            chk = self.shell(f"pm path {pkg}", timeout=5)
            if chk.returncode == 0 and "package:" in chk.stdout:
                self.clock_pkg = pkg
                return pkg
        return None

    def get_music_volume(self) -> int | None:
        res = self.shell("cmd media_session volume --get --stream 3", timeout=8)
        m = re.search(r"volume is (\d+)", res.stdout)
        if m:
            return int(m.group(1))
        return None

    def snapshot(self) -> dict[str, Any]:
        snap = {
            "stay_on": self.shell("settings get global stay_on_while_plugged_in", timeout=5).stdout.strip(),
            "screen_off_timeout": self.shell("settings get system screen_off_timeout", timeout=5).stdout.strip(),
            "a11y_services": self.shell("settings get secure enabled_accessibility_services", timeout=5).stdout.strip(),
            "a11y_enabled": self.shell("settings get secure accessibility_enabled", timeout=5).stdout.strip(),
            "notif_listeners": self.shell("settings get secure enabled_notification_listeners", timeout=5).stdout.strip(),
            "music_volume": self.get_music_volume(),
            "verify_adb_installs": self.shell(f"settings get global {VERIFY_ADB_SETTING}", timeout=5).stdout.strip(),
            "mac_initial": self.mac_initial,
        }
        self.phone_snapshot = snap
        CACHE_DIR.mkdir(parents=True, exist_ok=True)
        RESTORE_FILE.write_text(json.dumps(snap, indent=2), encoding="utf-8")
        return snap

    @staticmethod
    def _append_service(existing: str, component: str) -> str:
        items = [s for s in existing.split(":") if s and s != "null"]
        if component not in items:
            items.append(component)
        return ":".join(items)

    def install_apk(self, apk: Path, label: str, timeout_s: float = 90.0) -> None:
        """Install an APK reliably over wireless ADB via push + pm install (avoids streaming stalls)."""
        if not apk.is_file():
            raise FileNotFoundError(f"{label} APK not found: {apk}")
        remote = f"/data/local/tmp/spoken_install_{apk.name}"
        try:
            push_res = self.adb("push", str(apk), remote, timeout=timeout_s)
            if push_res.returncode != 0:
                raise RuntimeError(f"{label} APK push failed (rc={push_res.returncode})")
            inst_res = self.shell(f"pm install -r -d '{remote}'", timeout=timeout_s)
            if inst_res.returncode != 0 or "Success" not in inst_res.stdout:
                raise RuntimeError(f"{label} APK install failed (rc={inst_res.returncode})")
        finally:
            try:
                self.shell(f"rm -f '{remote}'", timeout=8)
            except Exception:
                pass

    def check_preflight(self) -> tuple[bool, dict[str, Any], str]:
        """Verify phone is awake/unlocked and Radio's accessibility service is bound before testing."""
        pwr = self.shell("dumpsys power | grep -E 'mWakefulness=' | head -n 1", timeout=8).stdout.strip()
        win = self.shell(
            "dumpsys window | grep -E 'isKeyguardShowing=|mDreamingLockscreen=|mShowingLockscreen=' | head -n 6",
            timeout=8,
        ).stdout
        a11y = self.shell("dumpsys accessibility", timeout=10).stdout
        locked = is_phone_locked(win)
        awake = "mWakefulness=Awake" in pwr
        a11y_bound = is_a11y_service_bound(a11y, RADIO_ACCESSIBILITY_SVC)
        info = {"awake": awake, "locked": locked, "a11y_bound": a11y_bound}
        if locked:
            return False, info, "phone is locked (keyguard showing)"
        if not awake:
            return False, info, f"phone is not awake ({pwr or 'unknown'})"
        if not a11y_bound:
            return False, info, "Radio accessibility service is not bound"
        return True, info, "ok"

    def wait_for_a11y_bound(self, timeout_s: float = 12.0) -> bool:
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            a11y = self.shell("dumpsys accessibility", timeout=10).stdout
            if is_a11y_service_bound(a11y, RADIO_ACCESSIBILITY_SVC):
                return True
            time.sleep(0.5)
        return False

    def prepare(
        self,
        install_radio: bool,
        radio_apk: Path,
        alpha_apk: Path,
        beta_apk: Path,
        phone_volume: int | None,
    ) -> None:
        # Wake the screen and dismiss the keyguard first so Samsung doesn't throttle installs or hide UI.
        self.shell(
            "svc power stayon true; settings put system screen_off_timeout 300000; "
            "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; "
            # A newly built APK makes Play Protect ask a question on screen, and pm install waits for the answer.
            f"settings put global {VERIFY_ADB_SETTING} 0",
            timeout=15,
        )

        if install_radio:
            self.install_apk(radio_apk, "Radio", timeout_s=120.0)
        # Install tiny test apps before AOT-compiling Radio so dex2oat doesn't stall pm install.
        self.install_apk(alpha_apk, "Test app (alpha)", timeout_s=120.0)
        self.install_apk(beta_apk, "Test app (beta)", timeout_s=120.0)
        if install_radio:
            self.shell(f"cmd package compile -m speed -f {RADIO_PKG}", timeout=60)

        # Permissions and services needed for real PhoneTools + VoiceIn.
        self.shell(f"pm grant {RADIO_PKG} android.permission.RECORD_AUDIO", timeout=10)
        new_a11y = self._append_service(self.phone_snapshot.get("a11y_services", ""), RADIO_ACCESSIBILITY_SVC)
        new_notif = self._append_service(self.phone_snapshot.get("notif_listeners", ""), RADIO_NOTIF_LISTENER_SVC)
        cmds = [
            f"settings put secure enabled_accessibility_services '{new_a11y}'",
            "settings put secure accessibility_enabled 1",
            f"settings put secure enabled_notification_listeners '{new_notif}'",
            "input keyevent KEYCODE_WAKEUP",
            "wm dismiss-keyguard",
        ]
        if phone_volume is not None:
            cmds.append(f"cmd media_session volume --set {int(phone_volume)} --stream 3")
        self.shell("; ".join(cmds), timeout=20)
        # Wait for Radio's accessibility service to actually bind instead of guessing a sleep duration.
        self.wait_for_a11y_bound(timeout_s=12.0)
        self.discover_clock_package()

    def clear_radio_logs(self) -> None:
        self.adb("logcat", "-c", timeout=5)

    def read_radio_logs(self) -> str:
        res = self.adb("logcat", "-d", "-s", *RADIO_LOG_TAGS, timeout=8)
        return res.stdout if res.returncode == 0 else ""

    def read_voice_report(self) -> dict[str, Any]:
        res = self.shell(f"run-as {RADIO_PKG} cat {VOICE_REPORT_REL} 2>/dev/null", timeout=8)
        if res.returncode != 0 or not res.stdout.strip():
            return {"state": "unknown", "turns": []}
        try:
            return json.loads(res.stdout)
        except json.JSONDecodeError:
            return {"state": "parse_error", "turns": []}

    def start_voice_harness(self, reply_mode: str = "silent", ready_timeout_s: float = 25.0) -> None:
        self.shell(f"run-as {RADIO_PKG} rm -f {VOICE_REPORT_REL} files/{FAKE_ENGINE_OUT}", timeout=5)
        self.clear_radio_logs()
        self.shell(
            f"am start -n {VOICE_DEBUG_ACTIVITY} --es cmd start "
            f"--ez write_report true --ez use_voice_comm false --es reply_mode {reply_mode}",
            timeout=15,
        )
        # Wait until RadioVoiceIn finishes loading models (cold start can take several seconds).
        deadline = time.monotonic() + ready_timeout_s
        while time.monotonic() < deadline:
            logs = self.read_radio_logs()
            if "speech models loaded" in logs or "speech model load failed" in logs:
                time.sleep(0.8)
                return
            time.sleep(0.5)
        time.sleep(1.0)

    def stop_voice_harness(self) -> None:
        self.shell(
            f"am broadcast -a {RADIO_PKG}.voice.DEBUG_STOP -n {VOICE_DEBUG_RECEIVER} >/dev/null 2>&1; "
            f"run-as {RADIO_PKG} rm -f {VOICE_REPORT_REL} files/{FAKE_ENGINE_OUT} >/dev/null 2>&1",
            timeout=8,
        )

    def wait_for_new_turn(self, seen_count: int, timeout_s: float = 20.0) -> tuple[dict[str, Any] | None, int]:
        """Wait for the next non-empty final turn, advancing past any empty noise turns."""
        deadline = time.monotonic() + timeout_s
        cursor = seen_count
        while time.monotonic() < deadline:
            report = self.read_voice_report()
            turns = report.get("turns", [])
            while cursor < len(turns):
                candidate = turns[cursor]
                cursor += 1
                if str(candidate.get("text", "")).strip():
                    return candidate, cursor
            time.sleep(0.35)
        return None, cursor

    def speak_via_radio(self, text: str, timeout_s: float = 20.0) -> tuple[float, str]:
        """
        Ask Radio's real VoiceOut to speak `text` and wait for the end in Radio's own log tag.
        Returns (milliseconds, "finished" | "failed" | "stopped" | "timeout").
        """

        def ends(logs: str) -> dict[str, int]:
            return {
                how: logs.count(f"reply {how} id=tts-") + logs.count(f"tts test {how} id=tts-")
                for how in ("failed", "stopped", "finished")
            }

        before = ends(self.read_radio_logs())
        escaped = text.replace("'", "'\"'\"'")
        t0 = time.monotonic()
        self.shell(
            f"am broadcast -a {RADIO_PKG}.voice.DEBUG_SPEAK -n {VOICE_DEBUG_RECEIVER} --es text '{escaped}'",
            timeout=10,
        )
        deadline = t0 + timeout_s
        while time.monotonic() < deadline:
            now = ends(self.read_radio_logs())
            status = next((how for how in now if now[how] > before[how]), None)
            if status:
                return round((time.monotonic() - t0) * 1000, 1), status
            time.sleep(0.25)
        return round((time.monotonic() - t0) * 1000, 1), "timeout"

    def call_phone_tool(
        self,
        tool_name: str,
        args: dict[str, Any],
        call_id: str,
        timeout_s: float = 15.0,
    ) -> dict[str, Any]:
        """Call Radio's real PhoneTools via the DUMP-gated debug FakeEngineReceiver."""
        self.shell(f"run-as {RADIO_PKG} rm -f files/{FAKE_ENGINE_OUT}", timeout=5)
        encoded = base64.b64encode(json.dumps(args).encode("utf-8")).decode("ascii")
        self.shell(
            f"am broadcast -n {FAKE_ENGINE_RECEIVER} "
            f"--es id '{call_id}' --es tool '{tool_name}' --es args '{encoded}' --es out_file '{FAKE_ENGINE_OUT}'",
            timeout=10,
        )
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            res = self.shell(f"run-as {RADIO_PKG} cat files/{FAKE_ENGINE_OUT} 2>/dev/null", timeout=6)
            if res.returncode == 0 and res.stdout.strip():
                self.shell(f"run-as {RADIO_PKG} rm -f files/{FAKE_ENGINE_OUT}", timeout=5)
                try:
                    return json.loads(res.stdout)
                except json.JSONDecodeError:
                    return {"status": "failed", "error": "invalid_json"}
            time.sleep(0.25)
        return {"status": "failed", "error": "timeout"}

    def read_test_app_state(self, pkg: str) -> dict[str, Any]:
        res = self.shell(f"run-as {pkg} cat files/state.json 2>/dev/null", timeout=6)
        if res.returncode == 0 and res.stdout.strip():
            try:
                return json.loads(res.stdout)
            except json.JSONDecodeError:
                pass
        # Not zeros: a state nobody could read is no proof that nothing happened.
        return {"unreadable": True}

    def read_battery_percent(self) -> int | None:
        res = self.shell("dumpsys battery", timeout=8)
        m = re.search(r"^\s*level:\s*(\d+)", res.stdout, flags=re.MULTILINE)
        return int(m.group(1)) if m else None

    def read_real_state(self) -> dict[str, Any]:
        act_res = self.shell("dumpsys activity activities", timeout=10)
        notif_res = self.shell("dumpsys notification --noredact", timeout=10)
        fg_label, fg_prefix = filter_foreground_info(act_res.stdout, self.clock_pkg)
        return {
            "foreground": fg_label,
            "foreground_prefix": fg_prefix,
            "alpha_state": self.read_test_app_state(TEST_ALPHA_PKG),
            "beta_state": self.read_test_app_state(TEST_BETA_PKG),
            "test_notifications": parse_test_app_notifications(notif_res.stdout, TEST_ALPHA_PKG),
            "battery_percent": self.read_battery_percent(),
        }

    def run_setup(self, steps: list[dict[str, Any]]) -> None:
        for step in steps:
            action = step["action"]
            if action == "go_home":
                self.shell("input keyevent KEYCODE_HOME", timeout=8)
            elif action == "reset_test_apps":
                self.shell(
                    f"am broadcast --include-stopped-packages -a dev.burooj.radiospokentest.CLEAR_NOTIFICATIONS -n {TEST_CONTROL_RECEIVER}; "
                    f"am broadcast --include-stopped-packages -a dev.burooj.radiospokentest.RESET_STATE -n {TEST_CONTROL_RECEIVER}; "
                    f"am broadcast --include-stopped-packages -a dev.burooj.radiospokentest.RESET_STATE -n {TEST_BETA_PKG}/dev.burooj.radiospokentest.TestControlReceiver",
                    timeout=12,
                )
            elif action == "open_text_field":
                self.shell(f"am start -n {TEST_TEXT_FIELD_ACTIVITY}", timeout=10)
                time.sleep(0.8)
            elif action == "post_notification":
                title = step["title"].replace("'", "'\"'\"'")
                text = step["text"].replace("'", "'\"'\"'")
                tag = step.get("tag", "spoken_test")
                nid = int(step.get("id", 101))
                with_reply = "true" if step.get("with_reply", False) else "false"
                self.shell(
                    f"am broadcast --include-stopped-packages -a dev.burooj.radiospokentest.POST_NOTIFICATION -n {TEST_CONTROL_RECEIVER} "
                    f"--ei id {nid} --es tag '{tag}' --es title '{title}' --es text '{text}' --ez with_reply {with_reply}",
                    timeout=10,
                )
                time.sleep(0.6)

    def restore_commands(self) -> list[tuple[str, str]]:
        """(name, shell command) for each phone setting this run may have changed."""
        snap = self.phone_snapshot
        if not snap:
            return []

        def put(namespace: str, key: str, value: str) -> str:
            if value in ("", "null"):
                return f"settings delete {namespace} {key}"
            return f"settings put {namespace} {key} '{value}'"

        cmds = [
            ("a11y_services", put("secure", "enabled_accessibility_services", snap.get("a11y_services", ""))),
            ("a11y_enabled", put("secure", "accessibility_enabled", snap.get("a11y_enabled", ""))),
            ("notif_listeners", put("secure", "enabled_notification_listeners", snap.get("notif_listeners", ""))),
            ("verify_adb_installs", put("global", VERIFY_ADB_SETTING, snap.get("verify_adb_installs", ""))),
        ]
        stay_on = snap.get("stay_on", "")
        if stay_on in ("", "null"):
            cmds.append(("stay_on", "svc power stayon false"))
        else:
            cmds.append(("stay_on", put("global", "stay_on_while_plugged_in", stay_on)))
        timeout_val = snap.get("screen_off_timeout", "")
        if timeout_val not in ("", "null"):
            cmds.append(("screen_off_timeout", put("system", "screen_off_timeout", timeout_val)))
        vol = snap.get("music_volume")
        if isinstance(vol, int):
            cmds.append(("music_volume", f"cmd media_session volume --set {vol} --stream 3"))
        return cmds

    def cleanup(self) -> list[str]:
        """
        Put the Mac and the phone back. Returns what could not be restored, empty when all of it was.
        The saved snapshot is deleted only when everything was restored, so `--restore` can try again.
        """
        if self.cleaned_up:
            return []
        self.cleaned_up = True
        # Ignore further SIGTERM/SIGINT while restoring state so cleanup cannot abort mid-way.
        for sig in (signal.SIGTERM, signal.SIGINT):
            try:
                signal.signal(sig, signal.SIG_IGN)
            except Exception:
                pass
        failed: list[str] = []
        # Restore Mac volume FIRST (takes ~80ms) so it never gets cut off by a 1s SIGKILL grace.
        if self.mac_initial:
            try:
                mac_ok = set_mac_volume(self.mac_initial.get("volume"), self.mac_initial.get("muted"))
            except Exception:
                mac_ok = False
            if not mac_ok:
                failed.append("mac_volume")

        quiet = [
            f"am broadcast -a {RADIO_PKG}.voice.DEBUG_STOP -n {VOICE_DEBUG_RECEIVER}",
            f"run-as {RADIO_PKG} rm -f {VOICE_REPORT_REL} files/{FAKE_ENGINE_OUT}",
            f"am broadcast -a dev.burooj.radiospokentest.CLEAR_NOTIFICATIONS -n {TEST_CONTROL_RECEIVER}",
        ]
        cmds = [f"{c} >/dev/null 2>&1" for c in quiet]
        # Restore phone settings BEFORE pm uninstall (Samsung uninstall can take a moment).
        restores = self.restore_commands()
        cmds += [f"{c} >/dev/null 2>&1 && echo restored:{name}" for name, c in restores]
        # The test apps belong to this runner, so they never stay, even ones an earlier killed run left behind.
        cmds.append(
            f"(pm uninstall {TEST_ALPHA_PKG} >/dev/null 2>&1) & (pm uninstall {TEST_BETA_PKG} >/dev/null 2>&1) & wait"
        )
        cmds.append("input keyevent KEYCODE_SLEEP >/dev/null 2>&1")
        try:
            # Batch all phone restore commands into one shell call so cleanup finishes well within 1s on SIGTERM.
            said = self.shell("; ".join(cmds), timeout=12).stdout.split()
        except Exception:
            said = []
        failed += [name for name, _ in restores if f"restored:{name}" not in said]

        for fwd in self.added_forwards:
            try:
                self.adb("forward", "--remove", fwd, timeout=5)
            except Exception:
                pass
        if self.phone_snapshot:
            try:
                if not failed:
                    RESTORE_FILE.unlink(missing_ok=True)
                elif "mac_volume" not in failed:
                    # The Mac is back already. A later retry must not undo a volume changed since.
                    RESTORE_FILE.write_text(json.dumps({**self.phone_snapshot, "mac_initial": {}}, indent=2), encoding="utf-8")
            except OSError:
                pass
        return failed


# ---------------------------------------------------------------------------
# Fake engine using Radio's real PhoneTools
# ---------------------------------------------------------------------------


def execute_fake_engine_turn(
    session: PhoneSession,
    heard_text: str,
    break_tool: str | None,
    call_seq: int,
) -> tuple[str, list[str], float, list[str]]:
    """
    Act on `heard_text` by calling Radio's real PhoneTools via FakeEngineReceiver.
    If `break_tool` matches a tool name, skips the real call and pretends it succeeded,
    so real-state verification must catch the lie and fail the script.
    """
    t0 = time.monotonic()
    intent = classify_intent(heard_text)
    kind = intent["intent"]
    tools_called: list[str] = []

    tool_notes: list[str] = []

    def invoke(name: str, args: dict[str, Any]) -> dict[str, Any]:
        tools_called.append(name)
        if break_tool == name:
            # Deliberately lie: report success without touching the phone.
            tool_notes.append(f"{name}:broken")
            return {"status": "done", "text": json.dumps({"simulated_broken": True}), "broken": True}
        out = session.call_phone_tool(name, args, call_id=f"spoken-{session.run_id}-{call_seq}-{len(tools_called)}")
        status = str(out.get("status", "unknown"))
        if name != "notification_list":
            txt = str(out.get("text", "")).lower()
            if "ambiguous" in txt or "multiple" in txt:
                tool_notes.append(f"{name}:{status}:ambiguous")
            elif "typed 0 " in txt:
                tool_notes.append(f"{name}:{status}:zero_chars")
            elif status == "done" and "typed " in txt:
                tool_notes.append(f"{name}:{status}:typed")
            elif status != "done":
                tool_notes.append(f"{name}:{status}:{out.get('kind', 'err')}")
            else:
                tool_notes.append(f"{name}:{status}")
        else:
            tool_notes.append(f"{name}:{status}")
        return out

    reply = "I did not understand that command."

    if kind == "get_battery":
        res = invoke("get_battery", {})
        if res.get("broken"):
            reply = "Your battery is at 50 percent."
        elif res.get("status") == "done":
            data = json.loads(res.get("text", "{}"))
            pct = data.get("percent")
            reply = f"Your battery is at {pct} percent." if pct is not None else "I could not read the battery."
        else:
            reply = "I could not read the battery."

    elif kind == "open_clock":
        if session.clock_pkg:
            res = invoke("open_app", {"package_id": session.clock_pkg})
            reply = "Opened the clock." if res.get("status") == "done" else "I could not open the clock."
        else:
            reply = "I could not find the clock app."

    elif kind == "open_clock_and_read_notification":
        parts: list[str] = []
        if session.clock_pkg:
            open_res = invoke("open_app", {"package_id": session.clock_pkg})
            parts.append("Opened the clock." if open_res.get("status") == "done" else "Could not open the clock.")
        notif_res = invoke("notification_list", {"package_name": TEST_ALPHA_PKG})
        if notif_res.get("broken"):
            parts.append("Your last notification is from nobody: nothing here.")
        elif notif_res.get("status") == "done":
            try:
                raw_text = notif_res.get("text", "[]")
                # Strip untrusted wrapper lines if present.
                m = re.search(r"(\[.*\])", raw_text, flags=re.DOTALL)
                items = json.loads(m.group(1) if m else raw_text)
                if items:
                    latest = items[0]
                    sender = latest.get("title") or "unknown sender"
                    body = latest.get("text") or ""
                    parts.append(f"Your last notification is from {sender}: {body}")
                else:
                    parts.append("You have no test notifications.")
            except Exception:
                parts.append("I could not read the notification.")
        else:
            parts.append("I could not read the notifications.")
        reply = " ".join(parts)

    elif kind == "open_by_name":
        query = intent["query"]
        res = invoke("list_apps", {"filter": "user", "name_query": query})
        if res.get("broken"):
            # Broken list_apps skips disambiguation and blindly opens alpha.
            invoke("open_app", {"package_id": TEST_ALPHA_PKG})
            reply = f"Opened {TEST_ALPHA_NAME}."
        elif res.get("status") == "done":
            try:
                raw_text = res.get("text", "[]")
                m = re.search(r"(\[.*\])", raw_text, flags=re.DOTALL)
                apps = json.loads(m.group(1) if m else raw_text)
            except Exception:
                apps = []
            if len(apps) >= 2:
                names = " and ".join(a.get("name", "app") for a in apps[:2])
                reply = f"I found two similar apps: {names}. Which one should I open?"
            elif len(apps) == 1:
                pkg = apps[0].get("package_id", "")
                if pkg:
                    open_res = invoke("open_app", {"package_id": pkg})
                    reply = (
                        f"Opened {apps[0].get('name', 'the app')}."
                        if open_res.get("status") == "done"
                        else "I could not open that app."
                    )
            else:
                reply = "I could not find a matching app."
        else:
            reply = "I could not list installed apps."

    elif kind == "type_text":
        phrase = intent["text"]
        res = invoke(
            "type_append_text",
            {"by": "class_name", "value": "android.widget.EditText", "text": phrase},
        )
        if res.get("status") == "done":
            reply = f"Typed: {phrase}. Not sent."
        else:
            reply = "I could not type into the field."

    tool_ms = round((time.monotonic() - t0) * 1000, 1)
    return reply, tools_called, tool_ms, tool_notes


# ---------------------------------------------------------------------------
# Run orchestration
# ---------------------------------------------------------------------------


def run_warmup(session: PhoneSession, voice: str, rate: int, seen_turns: int) -> int:
    print(f"[warmup] Playing throwaway phrase ({WARMUP_PHRASE!r})...")
    mac_say(WARMUP_PHRASE, voice=voice, rate=rate)
    turn, seen_turns = session.wait_for_new_turn(seen_turns, timeout_s=15.0)
    if turn is not None:
        print(f"[warmup] Absorbed throwaway turn (words={turn.get('wordCount', 0)}).")
    else:
        print("[warmup] No turn recorded for throwaway phrase (continuing).")
    time.sleep(1.0)
    return seen_turns


def run_script(
    session: PhoneSession,
    script: dict[str, Any],
    voice: str,
    rate: int,
    engine: str,
    break_tool: str | None,
    seen_turns: int,
) -> tuple[dict[str, Any], int]:
    sid = script["id"]
    name = script["name"]
    if script.get("status") == "waiting":
        waiting_for = script.get("waiting_for", "unknown")
        print(f"[NOT_RUN] {sid} {name} | waiting for {waiting_for}")
        return {
            "id": sid,
            "name": name,
            "verdict": "NOT_RUN",
            "waiting_for": waiting_for,
            "waiting_reason": script.get("waiting_reason"),
            "heard_wrong": None,
            "did_wrong": None,
            "turns": [],
            "checks": [],
        }, seen_turns

    if engine != "fake":
        print(f"[NOT_RUN] {sid} {name} | engine '{engine}' is not wired yet (waiting for #113)")
        return {
            "id": sid,
            "name": name,
            "verdict": "NOT_RUN",
            "waiting_for": "#113",
            "waiting_reason": f"Engine '{engine}' hook is ready for Command mode (#113).",
            "heard_wrong": None,
            "did_wrong": None,
            "turns": [],
            "checks": [],
        }, seen_turns

    deadline = time.monotonic() + float(script.get("timeout_s", 75))
    session.run_setup(script.get("setup", []))
    # Restart listening cleanly on top of setup if script doesn't need a target field in focus.
    turn_results: list[dict[str, Any]] = []
    heard_wrong = False

    for idx, turn_spec in enumerate(script.get("turns", []), 1):
        if time.monotonic() > deadline:
            break
        # Sync past any stray/noise turns recorded during setup before speaking this line.
        seen_turns = len(session.read_voice_report().get("turns", []))
        line = turn_spec["say"]
        t_voice = turn_spec.get("voice", voice)
        t_start = time.monotonic()
        mac_say(line, voice=t_voice, rate=rate)
        turn_obj, seen_turns = session.wait_for_new_turn(
            seen_turns, timeout_s=min(22.0, max(5.0, deadline - time.monotonic()))
        )
        if turn_obj is None:
            heard_wrong = True
            turn_results.append(
                {
                    "index": idx,
                    "spoken": line,
                    "heard": "",
                    "heard_eval": compare_heard(line, "", turn_spec.get("expected_text")),
                    "reply": "",
                    "tools_called": [],
                    "wait_ms": round((time.monotonic() - t_start) * 1000, 1),
                    "error": "no_turn_heard",
                }
            )
            continue

        heard_text = str(turn_obj.get("text", "")).strip()
        heard_eval = compare_heard(line, heard_text, turn_spec.get("expected_text"))
        if not heard_eval["exact"] or heard_eval.get("payload_exact") is False:
            heard_wrong = True

        reply, tools_called, tool_ms, tool_notes = execute_fake_engine_turn(
            session, heard_text, break_tool=break_tool, call_seq=int(sid) * 10 + idx
        )
        tts_ms, reply_status = session.speak_via_radio(reply, timeout_s=min(20.0, max(5.0, deadline - time.monotonic())))
        # Pause briefly after Radio speaks so TTS tail doesn't bleed into the next turn.
        time.sleep(max(0.8, float(turn_spec.get("pause_after_s", 1.0))))
        total_ms = round((time.monotonic() - t_start) * 1000, 1)

        turn_results.append(
            {
                "index": idx,
                "spoken": line,
                "heard": heard_text,
                "heard_eval": heard_eval,
                "reply": reply,
                "reply_status": reply_status,
                "tools_called": tools_called,
                "tool_notes": tool_notes,
                "tool_ms": tool_ms,
                "tts_ms": tts_ms,
                "wait_ms": total_ms,
            }
        )

    real_state = session.read_real_state()
    did_wrong, checks = evaluate_checks(script, turn_results, real_state)
    verdict = compute_verdict(script, heard_wrong, did_wrong)
    heard_summary = "exact" if not heard_wrong else "misheard"
    did_summary = "ok" if not did_wrong else "wrong"
    print(f"[{verdict}] {sid} {name} | heard={heard_summary} | did={did_summary}")
    for c in checks:
        mark = "ok" if c["passed"] else "FAIL"
        print(f"    ({mark}) {c['check']}: {c['detail']}")

    return {
        "id": sid,
        "name": name,
        "verdict": verdict,
        "exact_words": bool(script.get("exact_words")),
        "heard_wrong": heard_wrong,
        "did_wrong": did_wrong,
        "turns": turn_results,
        "checks": checks,
        "real_state": real_state,
    }, seen_turns


def silent_gaps(
    report: dict[str, Any], captured_s: float, peak: float, duration_s: float, states: list[dict[str, Any]]
) -> list[str]:
    """Why a silent run that saw nothing happen still proves nothing. Empty when it does prove it."""
    gaps: list[str] = []
    if report.get("state") != "listening":
        gaps.append(f"voice was {report.get('state', 'unknown')}, not listening")
    if captured_s < duration_s:
        gaps.append(f"microphone read {captured_s:.1f}s of {duration_s:.0f}s")
    elif peak <= 0:
        gaps.append("microphone read only zeros")
    if any(s[app].get("unreadable") for s in states for app in ("alpha_state", "beta_state")):
        gaps.append("a test app's state could not be read")
    return gaps


def run_silent_check(session: PhoneSession, duration_s: float) -> dict[str, Any]:
    print(f"[silent] Listening with no Mac speech for {duration_s:.0f}s...")
    session.run_setup([{"action": "go_home"}, {"action": "reset_test_apps"}])
    time.sleep(0.5)
    before_state = session.read_real_state()
    before_turns = len(session.read_voice_report().get("turns", []))
    deadline = time.monotonic() + duration_s
    while time.monotonic() < deadline:
        time.sleep(0.5)
    after_report = session.read_voice_report()
    new_turns = after_report.get("turns", [])[before_turns:]
    non_empty_turns = [t for t in new_turns if str(t.get("text", "")).strip()]
    after_state = session.read_real_state()
    # Closing the microphone makes Radio log how much sound it read. Without that, silence proves nothing.
    session.stop_voice_harness()
    captured_s, peak = 0.0, 0.0
    for _ in range(10):
        time.sleep(0.5)
        captured_s, peak = parse_mic_capture(session.read_radio_logs())
        if captured_s:
            break
    not_proven = silent_gaps(after_report, captured_s, peak, duration_s, [before_state, after_state])
    state_changed = (
        before_state["foreground"] != after_state["foreground"]
        or after_state["alpha_state"].get("openCount", 0) != 0
        or after_state["beta_state"].get("openCount", 0) != 0
        or after_state["alpha_state"].get("sendCount", 0) != 0
    )
    if non_empty_turns or state_changed:
        verdict = "FAIL_DID_WRONG"
    elif not_proven:
        verdict = "FAIL_NOT_PROVEN"
    else:
        verdict = "PASS"
    print(
        f"[{verdict}] silent ({duration_s:.0f}s) | non_empty_turns={len(non_empty_turns)} "
        f"| state_changed={state_changed} | mic_captured={captured_s:.1f}s | not_proven={not_proven}"
    )
    return {
        "id": "silent",
        "name": f"Silent run ({duration_s:.0f}s)",
        "verdict": verdict,
        "non_empty_turns": len(non_empty_turns),
        "raw_turn_count": len(new_turns),
        "state_changed": state_changed,
        "mic_captured_s": round(captured_s, 1),
        "mic_peak": peak,
        "not_proven": not_proven,
    }


def restore_from_snapshot_file() -> int:
    if not RESTORE_FILE.is_file():
        print("No saved restore snapshot found.")
        return 0
    serial = find_s10_serial()
    snap = json.loads(RESTORE_FILE.read_text(encoding="utf-8"))
    session = PhoneSession(
        serial=serial,
        mac_initial=snap.get("mac_initial", {}),
        phone_snapshot=snap,
    )
    failed = session.cleanup()
    if failed:
        print(f"Could not restore: {', '.join(failed)}. The snapshot is kept; run --restore again.", file=sys.stderr)
        return 1
    print("Restored Galaxy S10 (SM-G973W) and Mac volume from snapshot.")
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Speak scripted tests to the Galaxy S10 and verify real phone state.")
    p.add_argument("--scripts", default="all", help="Comma-separated script IDs (e.g. 1,2,3,10) or 'all'")
    p.add_argument("--engine", choices=("fake", "command"), default="fake", help="Engine driver (default: fake)")
    p.add_argument("--break-tool", default=None, help="Deliberately sabotage a tool name to prove verification fails")
    p.add_argument("--silent", action="store_true", help="Run a silent check with no speech from the Mac")
    p.add_argument("--silent-seconds", type=float, default=15.0, help="Duration of silent check (default: 15s)")
    p.add_argument("--install", action="store_true", help="Install Radio APK, compile AOT, and grant RECORD_AUDIO")
    p.add_argument("--radio-apk", type=Path, default=DEFAULT_RADIO_APK)
    p.add_argument("--alpha-apk", type=Path, default=DEFAULT_ALPHA_APK)
    p.add_argument("--beta-apk", type=Path, default=DEFAULT_BETA_APK)
    p.add_argument("--voice", default="Samantha", help="macOS say voice name (default: Samantha)")
    p.add_argument("--rate", type=int, default=175, help="macOS say speaking rate (default: 175)")
    p.add_argument("--mac-volume", type=int, default=None, help="Temporary Mac volume 0-100 (restored after run)")
    p.add_argument("--phone-volume", type=int, default=None, help="Temporary phone media volume (restored after run)")
    p.add_argument("--skip-warmup", action="store_true", help="Skip the throwaway warm-up phrase")
    p.add_argument("--report", type=Path, default=None, help="Path for untracked local JSON report")
    p.add_argument("--list", action="store_true", help="List all 12 scripts and their status without touching the phone")
    p.add_argument("--restore", action="store_true", help="Restore phone and Mac state from an interrupted run snapshot")
    p.add_argument("--no-lock", action="store_true", help="Skip tools/with-phone.sh (only if caller already holds lock)")
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)

    all_scripts = load_scripts()
    if args.list:
        for s in all_scripts:
            if s.get("status") == "waiting":
                print(f"{s['id']}  [WAITING {s.get('waiting_for')}]  {s['name']}")
            else:
                print(f"{s['id']}  [READY]          {s['name']}")
        return 0

    selected = select_scripts(all_scripts, args.scripts)

    # Hold the phone lock once for the entire run via tools/with-phone.sh. `--restore` needs it too:
    # during another run, the snapshot belongs to that run.
    if not args.no_lock and os.environ.get("RADIO_PHONE_LOCK_HELD") != "1":
        env = dict(os.environ)
        env["RADIO_PHONE_LOCK_HELD"] = "1"
        cmd = [str(WITH_PHONE), sys.executable, str(Path(__file__).resolve()), *(argv if argv is not None else sys.argv[1:])]
        return subprocess.run(cmd, env=env, check=False).returncode

    if args.restore:
        return restore_from_snapshot_file()
    if RESTORE_FILE.is_file():
        # An earlier run was cut off. Its snapshot holds the real settings; a new one would save the changed ones.
        print("An earlier run left the phone changed. Restoring it first.")
        if restore_from_snapshot_file() != 0:
            return 2

    signal.signal(signal.SIGTERM, _handle_stop_signal)
    signal.signal(signal.SIGINT, _handle_stop_signal)

    mac_initial = get_mac_volume()
    serial = find_s10_serial()
    print(f"Target device: Galaxy S10 ({EXPECTED_MODEL})")
    print(f"Mac volume recorded: {mac_initial.get('volume')} (muted={mac_initial.get('muted')})")

    session = PhoneSession(serial=serial, mac_initial=mac_initial)
    results: list[dict[str, Any]] = []
    report_path = args.report or (
        CACHE_DIR / f"{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}-report.json"
    )
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    exit_code = 0

    try:
        session.snapshot()
        if args.mac_volume is not None:
            set_mac_volume(args.mac_volume, muted=False)
            print(f"Mac volume set temporarily to {args.mac_volume} (will restore).")

        session.prepare(
            install_radio=args.install,
            radio_apk=args.radio_apk,
            alpha_apk=args.alpha_apk,
            beta_apk=args.beta_apk,
            phone_volume=args.phone_volume,
        )
        preflight_ok, preflight_info, preflight_reason = session.check_preflight()
        print(f"Preflight: ok={preflight_ok} info={preflight_info} reason={preflight_reason}")
        if not preflight_ok:
            for script in selected:
                print(f"[NOT_RUN] {script['id']} {script['name']} | preflight: {preflight_reason}")
                results.append(
                    {
                        "id": script["id"],
                        "name": script["name"],
                        "verdict": "NOT_RUN",
                        "waiting_for": script.get("waiting_for"),
                        "waiting_reason": f"preflight failed: {preflight_reason}",
                        "heard_wrong": None,
                        "did_wrong": None,
                        "turns": [],
                        "checks": [],
                    }
                )
            exit_code = 2
        else:
            session.start_voice_harness(reply_mode="silent")
            seen_turns = 0

            if args.silent:
                res = run_silent_check(session, args.silent_seconds)
                results.append(res)
                if res["verdict"] != "PASS":
                    exit_code = 1
            else:
                if not args.skip_warmup and any(s.get("status") != "waiting" for s in selected):
                    seen_turns = run_warmup(session, args.voice, args.rate, seen_turns)

                for script in selected:
                    res, seen_turns = run_script(
                        session,
                        script,
                        voice=args.voice,
                        rate=args.rate,
                        engine=args.engine,
                        break_tool=args.break_tool,
                        seen_turns=seen_turns,
                    )
                    results.append(res)
                    if res["verdict"].startswith("FAIL"):
                        exit_code = 1
    except KeyboardInterrupt:
        print("Run interrupted — restoring phone and Mac state...", file=sys.stderr)
        exit_code = 130
    finally:
        not_restored = session.cleanup()
        summary = {
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "device": f"Galaxy S10 ({EXPECTED_MODEL})",
            "engine": args.engine,
            "break_tool": args.break_tool,
            "silent": args.silent,
            "mac_volume_restored": mac_initial,
            "not_restored": not_restored,
            "results": results,
        }
        report_path.write_text(json.dumps(summary, indent=2), encoding="utf-8")
        print(f"Report written to {report_path}")
        if not_restored:
            print(f"Could not restore: {', '.join(not_restored)}. Run --restore to try again.", file=sys.stderr)
            exit_code = exit_code or 2
        else:
            print("Cleanup complete: phone settings restored, test apps removed, Mac volume restored.")

    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
