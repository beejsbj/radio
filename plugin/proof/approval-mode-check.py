#!/usr/bin/env python3
"""Which approval path does a flagged command take for a bot's own config, on the cockpit platform? (T-236)

Binds a Radio-shaped session in the bot's REAL profile home (read only), replaces the guardian model
with a stub that records it was asked and answers "escalate" (so no model is called and nothing is
spent), and judges a harmless `rm -rf` of a directory it creates. It prints the approval mode the
profile runs, whether the guardian was consulted, and the verdict. It never runs the command.

  HERMES_HOME=~/.hermes/profiles/otto hermes-agent/venv/bin/python plugin/proof/approval-mode-check.py
"""
import os, shutil, sys, tempfile, time
from pathlib import Path

os.environ["HERMES_DISABLE_LAZY_INSTALLS"] = "1"
os.environ["HERMES_EXEC_ASK"] = "1"
hermes_dir = Path(os.environ.get("HERMES_AGENT_DIR") or Path.home() / ".hermes" / "hermes-agent")
sys.path.insert(0, str(hermes_dir))
from approval import context as ctx, gate, smart  # noqa: E402
from gateway import session_context  # noqa: E402

work = Path(tempfile.mkdtemp(prefix="cockpit-mode-check-")); (work / "victim").mkdir()
asked = []
def stub(command, description):
    asked.append((command, description)); return "escalate"
smart._smart_approve = stub
for mod in (gate,):
    if hasattr(mod, "_smart_approve"): mod._smart_approve = stub
ctx._get_approval_timeout = lambda: 1
session_context.set_session_vars(platform="cockpit", chat_id="otto", chat_type="dm", user_id="burooj", session_key="agent:cockpit:dm:modecheck")
print("HERMES_HOME:", os.environ.get("HERMES_HOME"))
print("approval mode:", ctx._get_approval_mode())
verdict = gate.check_dangerous_command(f"rm -rf {work}/victim", "local")
print("guardian consulted:", bool(asked), asked[:1])
print("verdict: approved=%s status=%s" % (verdict.get("approved"), verdict.get("status")), "|", str(verdict.get("message"))[:100].replace("\n", " "))
shutil.rmtree(work, ignore_errors=True)
