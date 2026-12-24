"""
Talks to Command mode for `tools/spoken-tests.py --engine command`: Radio's own talk button, microphone, questions and
voice, through the debug-only CommandDebugReceiver. Nothing here acts for Radio; it only listens in.
"""

from __future__ import annotations

import json
import os
import re
import time
from typing import Any, Callable
from urllib.parse import urlparse

RADIO_PKG = "dev.burooj.cockpitradio"
RECEIVER = f"{RADIO_PKG}/{RADIO_PKG}.command.CommandDebugReceiver"
ACTION = f"{RADIO_PKG}.command.DEBUG_"
HOME_SCREEN = f"{RADIO_PKG}/com.danielealbano.androidremotecontrolmcp.ui.MainActivity"
CONVERSATION = "no_backup/radio-conversation.json"
# Where Radio looks for its model service unless told otherwise.
SERVICE_PORT = 18644

ASKS_NOTHING = 'name="ask_first" value="false"'

WARMUP_PHRASE = "Hello."
RESTING = ("LISTENING", "IDLE", "MUTED", "ERROR")
UNHEARD_S = 12.0
QUIET_LOOKS = 3


def parse_status(broadcast_output: str) -> dict[str, Any]:
    """What CommandDebugReceiver answered, from what `am broadcast` prints. Empty when it didn't."""
    found = re.search(r'data="(\{.*\})"', broadcast_output, flags=re.DOTALL)
    try:
        return json.loads(found.group(1)) if found else {}
    except json.JSONDecodeError:
        return {}


def is_at_rest(status: dict[str, Any], typed: bool = False) -> bool:
    """Radio has nothing left to do or say, or waits for an answer. It isn't listening for one when he types."""
    if typed and status.get("question"):
        return status.get("phase") != "SPEAKING"
    return status.get("phase") in RESTING and (not status.get("job") or bool(status.get("question")))


def others_with_a_reply(dumpsys_output: str, test_pkg: str) -> int:
    """How many notifications of other apps can be answered. Only counted: whose they are and what they say is private."""
    count = 0
    other = False
    for line in dumpsys_output.splitlines():
        if "NotificationRecord(" in line:
            other = f"pkg={test_pkg} " not in line
        elif other and re.search(r'\[\d+\] "(?:reply|respond|answer)', line, flags=re.IGNORECASE):
            count += 1
            other = False
    return count


def is_expected_question(status: dict[str, Any], expected: list[str]) -> bool:
    """Whether the question on the screen is the one the next line answers. A yes to any other could do anything."""
    question = str(status.get("question") or "").casefold()
    return bool(question) and all(part.casefold() in question for part in expected)


class CommandDriver:
    def __init__(self, session: Any, say: Callable[[str], None], typed: bool = False) -> None:
        self.session = session
        self.say = say
        self.typed = typed
        self.reads = 0

    def send(self, action: str, extras: str = "") -> str:
        return self.session.shell(f"am broadcast -n {RECEIVER} -a {ACTION}{action} {extras}", timeout=15).stdout

    def status(self) -> dict[str, Any]:
        return parse_status(self.send("STATUS"))

    def conversation(self) -> list[dict[str, Any]]:
        res = self.session.shell(f"run-as {RADIO_PKG} cat {CONVERSATION} 2>/dev/null", timeout=8)
        try:
            return json.loads(res.stdout)
        except json.JSONDecodeError:
            return []

    def start(self, offline: bool) -> str:
        """Opens Radio and presses its talk button. Returns the model that answers."""
        if ASKS_NOTHING in self.session.shell(f"run-as {RADIO_PKG} cat shared_prefs/radio.xml 2>/dev/null", timeout=8).stdout:
            raise RuntimeError("“Ask before sending” is off in Radio's settings, and these scripts count on its question")
        service = os.environ.get("RADIO_MODEL_SERVICE_URL")
        if offline or service:
            self.session.reverse(SERVICE_PORT, None if offline else urlparse(service).port)
        key = os.environ.get("RADIO_MODEL_SERVICE_KEY")
        self.session.shell(f"am start -n {HOME_SCREEN}", timeout=15)
        time.sleep(3)
        self.send("CONFIGURE", f"--es model_service_key '{key}'" if key and not offline else "")
        time.sleep(3)
        model = str(self.status().get("model") or "none")
        if offline != ("phone" in model.lower()):
            raise RuntimeError(f"wanted {'only the phone itself' if offline else 'a hosted model'}, and {model} answers")
        if not self.typed:
            self.session.open_microphone(lambda: self.send("TALK"))
        return model

    def turn(self, line: str, limit_s: float) -> dict[str, Any]:
        """Says one line and waits until Radio is done with it, spoken answer and all."""
        before = {entry.get("id") for entry in self.conversation()}
        failed_before = self.session.read_radio_logs().count("failed=true")
        if self.typed:
            quoted = line.replace("'", "'\"'\"'")
            self.send("SEND", f"--es text '{quoted}'")
        else:
            self.say(line)
        said_at = time.monotonic()
        quiet = 0
        while True:
            status = self.status()
            new = [entry for entry in self.conversation() if entry.get("id") not in before]
            heard = [entry["text"] for entry in new if entry.get("role") == "HIM"]
            waited = time.monotonic() - said_at
            quiet = quiet + 1 if is_at_rest(status, self.typed) and (heard or waited > UNHEARD_S) else 0
            if quiet >= QUIET_LOOKS or waited > limit_s:
                break
            time.sleep(0.4)
        failed = self.session.read_radio_logs().count("failed=true") > failed_before
        return {
            "heard": " ".join(heard),
            "reply": " ".join(entry["text"] for entry in new if entry.get("role") in ("RADIO", "ERROR")),
            "reply_status": "failed" if failed else "finished" if quiet >= QUIET_LOOKS else "timeout",
            "question": status.get("question"),
            "aloud": status.get("aloud"),
            "tools_called": [entry.get("toolName") for entry in new if entry.get("role") == "TOOL"],
            "wait_ms": round(waited * 1000, 1),
        }

    def drop_question(self) -> None:
        """A question the last script left open would take the next line for its answer. Typed, so nobody hears it."""
        if self.status().get("question"):
            self.send("SEND", "--es text cancel")
            time.sleep(1.5)

    def screen_shows(self, words: list[str]) -> dict[str, bool] | None:
        """Which of [words] are on the screen, "a|b" being either. The rest of what is there is never kept. None when it can't be read."""
        self.reads += 1
        out = self.session.call_phone_tool("get_screen_state", {}, f"spoken-{self.session.run_id}-screen-{self.reads}")
        if out.get("status") != "done":
            return None
        text = str(out.get("text", "")).casefold()
        return {word: any(either in text for either in word.casefold().split("|")) for word in words}
