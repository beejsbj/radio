"""Switch-off check for the app tests: break one behaviour at a time, run the unit tests, put it back.

    python3 app/proof/switch-off-check.py        # from the repository root; on bjslab inside
                                                 # cockpit resources run --profile local-small

Each break names the tests that must go red. The check passes when every break turns its named tests
red and the untouched suite is green before and after. Files are restored even when a run fails.
"""

from __future__ import annotations

import re
import signal
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAIN = ROOT / "app" / "app" / "src" / "main" / "java" / "dev" / "burooj" / "cockpitradio"
RESULTS = ROOT / "app" / "app" / "build" / "test-results" / "testDebugUnitTest"

BREAKS = [
    {
        "name": "the codec stops mapping message.delta (a growing reply)",
        "file": MAIN / "backend" / "ContractCodec.kt",
        "old": '"message.delta" -> ConversationEvent.BotText(',
        "new": '"message.delta.off" -> ConversationEvent.BotText(',
        "must_fail": [
            "reads the recorded stream into conversation events",
            "a streamed reply grows in place, in one message, then completes",
            "a reply captured from Hermes Agent grows in place across its partials",
            "a captured reply grows in one bubble on screen, then completes",
        ],
    },
    {
        "name": "the reducer adds a new bubble for every partial instead of updating it in place",
        "file": MAIN / "conversation" / "Transcript.kt",
        "old": "return if (index < 0) copy(messages = messages + message)",
        "new": "return if (true) copy(messages = messages + message)",
        "must_fail": [
            "a streamed reply grows in place, in one message, then completes",
            "a reply captured from Hermes Agent grows in place across its partials",
        ],
    },
    # T-210 review fixes
    {
        "name": "a turn ending closes every partial message of the bot, not only its own turn's",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": "AND complete = 0 AND turn = ?\",",
        "new": "AND complete = 0 AND ? IS NOT NULL\",",
        "only": ["*ConversationStoreTest*"],
        # The reopen test stays green here on purpose: the stream cursor means the old turn's event never replays.
        # Each protects against the bug on its own; the cursor's own break is the next one.
        "must_fail": ["a turn ending finishes only that turn's messages"],
    },
    {
        "name": "a complete history page no longer corrects a message that was closed early",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": "\"UPDATE message SET text = ?, complete = 1 WHERE bot = ? AND id = ? AND author = 'bot'\",\n                cleaned(m.text), botId, m.messageId,",
        "new": "\"UPDATE message SET text = ?, complete = 1 WHERE bot = ? AND id = ? AND author = 'bot' AND complete = 0\",\n                cleaned(m.text), botId, m.messageId,",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a message finished early is corrected by a later history page holding the whole text"],
    },
    {
        "name": "an event at or below the stream cursor is applied again",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": "if (event.seq > 0 && cursor != null && event.seq <= cursor.seq) return@write",
        "new": "if (false) return@write",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["an event older than the stream cursor is not applied again, so it cannot resurrect a deleted message"],
    },
    {
        "name": "the sync always asks the stream to replay from the start",
        "file": MAIN / "store" / "ConversationSync.kt",
        "old": "val after = store.streamCursor(botId) ?: StreamCursor(null, 0L)",
        "new": "val after = StreamCursor(null, 0L)",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a reconnect resumes from the last event seen, not from the start",
                      "after the app restarts the stream resumes from where the last run stopped"],
    },
    {
        "name": "a backend restart no longer ends the reply in progress or says so",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": "if (unfinished || readWorking(event.botId)) {",
        "new": "if (false) {",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a backend restart ends the reply in progress and says it was cut off"],
    },
    {
        "name": "a stream that opens and says nothing is not shown as connected",
        "file": MAIN / "store" / "ConversationSync.kt",
        "old": "_status.update { it.copy(connected = true, problem = null) }\n                            backoffMs",
        "new": "if (event !is ConversationEvent.StreamOpened) _status.update { it.copy(connected = true, problem = null) }\n                            backoffMs",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a quiet bot shows as connected as soon as its stream opens",
                      "after a backend restart with nothing to replay, the stream still shows as connected"],
    },
    {
        "name": "a failure the backend client did not wrap ends the outbox",
        "file": MAIN / "store" / "Outbox.kt",
        "old": "} catch (e: Exception) {",
        "new": "} catch (e: java.io.FileNotFoundException) {",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a response that breaks apart does not stop the outbox"],
    },
    {
        "name": "an unreadable answer escapes the client as a decoder's exception",
        "file": MAIN / "backend" / "HermesBackend.kt",
        "old": "throw BackendException.BadAnswer(e)",
        "new": "throw e",
        "only": ["*HermesBackendTest*"],
        "must_fail": ["an answer that is not what the contract promises is a retryable BadAnswer, not a decoder's exception"],
    },
    {
        "name": "catch-up walks one page and stops, as a capped walk did",
        "file": MAIN / "store" / "ConversationSync.kt",
        "old": "before = page.nextBefore\n        }\n        val firstSync",
        "new": "break\n        }\n        val firstSync",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["catching up after an absence longer than any page limit leaves no hole"],
    },
    {
        "name": "the fake's dropped-connection marker is filtered out before it is recognised",
        "file": MAIN / "backend" / "FakeBackend.kt",
        "old": "live.takeWhile { !(it is ConversationEvent.Unknown && it.type == CONNECTION_DROPPED) }\n                .filter { it.botId == botId }",
        "new": "live.filter { it.botId == botId }\n                .takeWhile { !(it is ConversationEvent.Unknown && it.type == CONNECTION_DROPPED) }",
        "only": ["*FakeBackendTest*", "*ConversationStoreTest*"],
        "must_fail": ["dropping the connection really ends an open stream, and the next one replays what was published",
                      "a reconnect resumes from the last event seen, not from the start"],
    },
    {
        "name": "history text keeps Hermes Agent's streaming cursor",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": "if (m.fromBurooj) m.text else cleaned(m.text), m.complete",
        "new": "m.text, m.complete",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a partial reply that first arrives in a history page has no streaming cursor in its text"],
    },
    {
        "name": "the database carries no schema version",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": 'db.execute("PRAGMA user_version = $SCHEMA_VERSION")',
        "new": "",
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["the database carries a schema version for the first migration to start from"],
    },
    {
        "name": "a failed turn is no longer shown",
        "file": MAIN / "store" / "ConversationStore.kt",
        "old": '"failure" -> "The turn failed."',
        "new": '"failure" -> null',
        "only": ["*ConversationStoreTest*"],
        "must_fail": ["a failed or cancelled turn is shown plainly, once, even when its event is replayed"],
    },
]


def run_tests(only: list[str] | None = None) -> tuple[int, set[str], str]:
    command = ["app/build.sh", "testDebugUnitTest"]
    for pattern in only or []:
        command += ["--tests", pattern]
    proc = subprocess.run(command, cwd=ROOT, capture_output=True, text=True)
    out = proc.stdout + proc.stderr
    failed = set(re.findall(r"^\w+ > (.+) FAILED$", out, re.M))
    totals = re.findall(r"^(\d+ tests completed.*)$", out, re.M)
    passed = sum(len(re.findall(r"<testcase ", p.read_text())) for p in RESULTS.glob("TEST-*.xml"))
    summary = totals[-1] if totals else f"{passed} tests, all passed" if proc.returncode == 0 else "(no summary)"
    return proc.returncode, failed, summary


def main() -> int:
    """With numbers as arguments (1-based, into BREAKS) only those breaks run, so a long list can be
    split across jobs; the untouched baseline and restored runs then happen once, with the first number
    given as ``0``."""
    wanted = {int(a) for a in sys.argv[1:]}
    ok = True
    if not wanted or 0 in wanted:
        code, failed, summary = run_tests()
        print(f"baseline: exit {code}: {summary}")
        ok &= code == 0
    for n, b in enumerate(BREAKS, 1):
        if wanted and n not in wanted:
            continue
        original = b["file"].read_text()
        assert original.count(b["old"]) == 1, f"break target not unique: {b['name']}"
        try:
            b["file"].write_text(original.replace(b["old"], b["new"]))
            code, failed, summary = run_tests(b.get("only"))
        finally:
            b["file"].write_text(original)
        hit = all(t in failed for t in b["must_fail"])
        ok &= hit and code != 0
        print(f"break: {b['name']}: exit {code}: {summary}")
        print(f"  failed: {'; '.join(sorted(failed)) or 'none'}")
        print(f"  expected red: {'yes' if hit else 'NO'}")
    if not wanted or 0 in wanted:
        code, failed, summary = run_tests()
        print(f"restored: exit {code}: {summary}")
        ok &= code == 0
    print("switch-off check:", "passed" if ok else "FAILED")
    return 0 if ok else 1


def _restore_on_terminate(_signum, _frame):
    """A cancel or a job timeout sends SIGTERM, which would skip the ``finally`` that puts the broken
    file back. Turning it into an exit runs the restore."""
    sys.exit(143)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, _restore_on_terminate)
    sys.exit(main())
