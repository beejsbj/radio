#!/usr/bin/env python3
"""Does a command that needs approval run, over the `cockpit` platform, without anyone approving it?

T-236 gives the bots a terminal over Radio, so this is asked first. It plays a turn on the
`cockpit` platform against Hermes Agent's own approval gate (`approval.gate.check_dangerous_command`,
the guard the terminal tool calls) and prints the verdict for a harmless probe command: a recursive
delete of a directory the probe creates itself, in a temporary HERMES_HOME. It never runs the
command; the live probe in docs/tool-parity.md does that, after this passes.

  hermes-agent/venv/bin/python plugin/proof/approval-probe.py

Run it with Hermes Agent's own Python. Exit 0 when every case holds:

  1. no one can be asked (no approval callback registered): not approved
  2. someone is asked and nobody answers (the approval timeout, shortened here): not approved,
     and the request reached the notifier, so a person could have answered it
  3. someone is asked and answers /deny: not approved
  4. someone is asked and answers /approve: approved (the gate is a gate, not a wall)
"""
from __future__ import annotations

import os
import shutil
import sys
import tempfile
import threading
import time
from pathlib import Path

home = Path(tempfile.mkdtemp(prefix="cockpit-approval-probe-home-"))
work = Path(tempfile.mkdtemp(prefix="cockpit-approval-probe-"))
os.environ["HERMES_HOME"] = str(home)  # no real config, allowlist or deny rule can leak in
# The bots run approvals.mode "smart" (Hermes Agent's default): a guardian model may approve a command
# it judges benign, on every platform alike. This probe asks about the human gate, so it pins
# "manual" and calls no model.
(home / "config.yaml").write_text("approvals:\n  mode: manual\n")
os.environ["HERMES_DISABLE_LAZY_INSTALLS"] = "1"  # importing Hermes Agent must not sync or relaunch the install
os.environ["HERMES_EXEC_ASK"] = "1"  # the gateway sets this for the whole process
for name in ("HERMES_YOLO_MODE", "HERMES_INTERACTIVE", "HERMES_CRON_SESSION", "HERMES_SINGLE_QUERY_SESSION"):
    os.environ.pop(name, None)
hermes_dir = Path(os.environ.get("HERMES_AGENT_DIR") or Path.home() / ".hermes" / "hermes-agent")
sys.path.insert(0, str(hermes_dir))

from approval import context as approval_context  # noqa: E402
from approval import gate  # noqa: E402
from gateway import session_context  # noqa: E402

SESSION_KEY = "agent:cockpit:dm:probe"
victim = work / "victim"
victim.mkdir()
(victim / "keep.txt").write_text("still here\n")
COMMAND = f"rm -rf {victim}"  # matches Hermes Agent's recursive-delete pattern


def play_turn(*, notifier=None, timeout: int = 2):
    """One terminal call on the cockpit platform, as the gateway binds a Radio turn."""
    gate.clear_session(SESSION_KEY)
    tokens = session_context.set_session_vars(
        platform="cockpit", chat_id="otto", chat_type="dm", user_id="burooj", user_name="Burooj",
        session_key=SESSION_KEY)
    if notifier is not None:
        gate.register_gateway_notify(SESSION_KEY, notifier)
    original = approval_context._get_approval_timeout
    approval_context._get_approval_timeout = lambda: timeout
    try:
        return gate.check_dangerous_command(COMMAND, "local")
    finally:
        approval_context._get_approval_timeout = original
        if notifier is not None:
            gate.unregister_gateway_notify(SESSION_KEY)
        session_context.clear_session_vars(tokens)


results: list[tuple[str, bool, str]] = []


def record(name: str, ok: bool, detail: str) -> None:
    results.append((name, ok, detail))
    print(f"{'PASS' if ok else 'FAIL'}  {name}: {detail}")


def summary(verdict: dict) -> str:
    return f"approved={verdict.get('approved')} status={verdict.get('status')} message={str(verdict.get('message'))[:110]!r}"


# 1. No notifier: nobody can be asked.
verdict = play_turn()
record("no approval callback: not approved", verdict.get("approved") is False, summary(verdict))

# 2. Asked, never answered.
asked: list[dict] = []
started = time.monotonic()
verdict = play_turn(notifier=asked.append, timeout=2)
record("asked and unanswered: not approved", verdict.get("approved") is False, summary(verdict))
record("asked and unanswered: the request reached the notifier",
       len(asked) == 1 and asked[0].get("command") == COMMAND,
       f"notifier calls={len(asked)} description={asked[0].get('description') if asked else None!r}")
record("asked and unanswered: it waited rather than failing at once",
       time.monotonic() - started >= 1.5, f"{time.monotonic() - started:.1f}s")


# 3 and 4. A person answers /deny or /approve while the turn waits.
def answering(choice: str):
    def notifier(data: dict) -> None:
        def answer():
            time.sleep(0.3)
            gate.resolve_gateway_approval(SESSION_KEY, choice)
        threading.Thread(target=answer, daemon=True).start()
    return notifier


verdict = play_turn(notifier=answering("deny"), timeout=10)
record("asked and denied: not approved", verdict.get("approved") is False, summary(verdict))
verdict = play_turn(notifier=answering("once"), timeout=10)
record("asked and approved once: approved", verdict.get("approved") is True, summary(verdict))

# The probe command was only ever judged, never run.
record("the probe directory is untouched", (victim / "keep.txt").exists(), str(victim))

shutil.rmtree(work, ignore_errors=True)
shutil.rmtree(home, ignore_errors=True)
failed = [name for name, ok, _ in results if not ok]
print(f"{len(results) - len(failed)}/{len(results)} checks hold" + (f"; failed: {', '.join(failed)}" if failed else ""))
sys.exit(1 if failed else 0)
