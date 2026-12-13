"""Red-first check for the plugin tests: break one behaviour at a time, run the tests, put it back.

    python3 plugin/proof/mutation-check.py        # from the repository root, on bjslab via the queue

Each mutation names the tests that must go red. The check passes when every mutation turns its
named tests red and the untouched suite is green before and after. Files are restored even when a
run fails.
"""

from __future__ import annotations

import re
import signal
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PKG = ROOT / "plugin" / "cockpit"

MUTATIONS = [
    {
        "name": "the adapter stops checking that a bot is routed",
        "file": PKG / "adapter.py",
        "old": 'if (source.profile or None) != expected or getattr(source, "profile_route_rejected", False):',
        "new": "if False:",
        "must_fail": ["test_a_bot_without_a_route_is_refused_before_it_reaches_the_gateway"],
    },
    {
        "name": "the stream stops carrying the appended delta",
        "file": PKG / "adapter.py",
        "old": '"delta": contract.appended_suffix(previous, text),',
        "new": '"delta": None,',
        "must_fail": ["test_a_streamed_reply_grows_in_place_on_the_bot_stream"],
    },
    {
        "name": "the key store stops rereading its file after a revocation",
        "file": PKG / "keys.py",
        "old": "if stamp != self._stamp:",
        "new": "if self._stamp is None:",
        "must_fail": ["test_revoked_key_is_refused_by_a_store_that_already_loaded_it"],
    },
    # T-210
    {
        "name": "history pages come back oldest first instead of newest first",
        "file": PKG / "history.py",
        "old": "ORDER BY position DESC LIMIT",
        "new": "ORDER BY position ASC LIMIT",
        "must_fail": ["test_history_pages_walk_back_through_one_bots_conversation"],
    },
    {
        "name": "a late partial message reopens a completed one",
        "file": PKG / "history.py",
        "old": '"WHERE messages.complete = 0 OR excluded.complete = 1",',
        "new": '"WHERE 1",',
        "must_fail": ["test_a_late_partial_does_not_reopen_a_completed_message"],
    },
    {
        "name": "the same id with different text is no longer refused",
        "file": PKG / "server.py",
        "old": 'if earlier["text"] != text:',
        "new": "if False:",
        "must_fail": ["test_the_same_id_with_different_text_is_a_conflict"],
    },
    {
        "name": "a send in flight is not remembered, so a second request reaches the bot",
        "file": PKG / "server.py",
        "old": "in_flight[key] = (text, done)",
        "new": "pass",
        "must_fail": ["test_two_requests_in_flight_together_reach_the_bot_once"],
    },
    {
        "name": "the duplicate check ignores what the durable log holds",
        "file": PKG / "server.py",
        "old": "earlier = await hub.log.user_message(bot_id, client_message_id)",
        "new": "earlier = None",
        "must_fail": ["test_sending_the_same_message_twice_reaches_the_bot_once",
                      "test_a_retry_after_a_gateway_restart_still_reaches_the_bot_once"],
    },
    # T-210 review fixes
    {
        "name": "the adapter records and echoes a message whether or not the gateway took it",
        "file": PKG / "adapter.py",
        "old": 'if getattr(event, "_gateway_accepted", False) is not True:',
        "new": "if False:",
        "must_fail": ["test_a_message_the_gateway_drops_is_not_recorded_so_the_retry_reaches_the_bot"],
    },
    {
        "name": "a duplicate in flight no longer waits for the first copy",
        "file": PKG / "server.py",
        "old": "            await asyncio.wait({finished})\n",
        "new": "            break\n",
        "must_fail": ["test_two_requests_in_flight_together_reach_the_bot_once"],
    },
    {
        "name": "the log writes on the event loop again",
        "file": PKG / "history.py",
        "old": "self._worker.submit(self._record, event).add_done_callback(_report_failure)",
        "new": "self._record(event)",
        "must_fail": ["test_writing_and_reading_the_log_leave_the_event_loop_free"],
    },
    {
        "name": "history accepts a before that can't be a position",
        "file": PKG / "server.py",
        "old": " or (before is not None and not 1 <= before <= MAX_POSITION)",
        "new": "",
        "must_fail": ["test_before_must_be_a_position_that_can_exist"],
    },
    {
        "name": "a reply cut off by a restart stays marked as streaming",
        "file": PKG / "history.py",
        "old": 'self._db.execute("UPDATE messages SET complete = 1 WHERE complete = 0")',
        "new": "pass",
        "must_fail": ["test_a_reply_cut_off_by_a_restart_is_closed_in_history_after_it"],
    },
    # T-210 review fixes, round 2
    {
        "name": "something awaits between the in-flight check and claiming the slot again",
        "file": PKG / "server.py",
        "old": "in_flight[key] = (text, done)",
        "new": "await asyncio.sleep(0); in_flight[key] = (text, done)",
        "must_fail": ["test_copies_arriving_together_while_the_log_is_read_reach_the_bot_once",
                      "test_a_different_text_under_the_same_id_is_refused_while_the_log_is_read",
                      "test_many_waiters_woken_by_a_failed_first_copy_retry_exactly_once"],
    },
    {
        "name": "a record that loses the race with close() raises into the event stream again",
        "file": PKG / "history.py",
        "old": "        except RuntimeError:\n            # close() ran",
        "new": "        except KeyError:\n            # close() ran",
        "must_fail": ["test_recording_while_the_log_is_closing_never_raises_into_the_event_stream"],
    },
    # T-232
    {
        "name": "a T-210 database is not migrated, so it has no kind column",
        "file": PKG / "history.py",
        "old": 'if "kind" not in columns:',
        "new": "if False:",
        "must_fail": ["test_a_t210_database_is_migrated_in_place_and_its_rows_read_back_as_plain_messages"],
    },
    {
        "name": "history pages report every message as plain text",
        "file": PKG / "history.py",
        "old": '"kind": kind,',
        "new": '"kind": "text",',
        "must_fail": ["test_history_pages_return_each_messages_kind_as_the_stream_sends_it",
                      "test_a_t210_database_is_migrated_in_place_and_its_rows_read_back_as_plain_messages"],
    },
    {
        "name": "a voice turn is stored without its kind",
        "file": PKG / "history.py",
        "old": 'str(data.get("kind") or contract.DEFAULT_MESSAGE_KIND)',
        "new": "contract.DEFAULT_MESSAGE_KIND",
        "must_fail": ["test_history_pages_return_each_messages_kind_as_the_stream_sends_it",
                      "test_a_t210_database_is_migrated_in_place_and_its_rows_read_back_as_plain_messages"],
    },
    {
        "name": "a duplicate echoes the retry's kind, not the original's",
        "file": PKG / "server.py",
        "old": '"kind": earlier["kind"], "duplicate": True,',
        "new": '"kind": kind, "duplicate": True,',
        "must_fail": ["test_a_duplicate_echoes_the_originals_kind_not_the_retrys"],
    },
    {
        "name": "the log keeps the first complete copy again, so a later page sets the phone back",
        "file": PKG / "history.py",
        "old": '"WHERE messages.complete = 0 OR excluded.complete = 1",',
        "new": '"WHERE messages.complete = 0",',
        "must_fail": ["test_a_later_complete_copy_replaces_an_earlier_one_as_it_does_on_the_phone"],
    },
]


def run_tests() -> tuple[int, str]:
    proc = subprocess.run(["plugin/test.sh", "-rA"], cwd=ROOT, capture_output=True, text=True)
    return proc.returncode, proc.stdout + proc.stderr


def failed_tests(output: str) -> set[str]:
    return set(re.findall(r"^(?:FAILED|ERROR) \S+::(\w+)", output, re.M))


def summary(output: str) -> str:
    lines = [l for l in output.splitlines() if re.search(r"\d+ (passed|failed)", l)]
    return lines[-1].strip("= ") if lines else "(no summary)"


def main() -> int:
    ok = True
    code, out = run_tests()
    print(f"baseline: exit {code}: {summary(out)}")
    ok &= code == 0
    for m in MUTATIONS:
        original = m["file"].read_text()
        assert original.count(m["old"]) == 1, f"mutation target not unique: {m['name']}"
        try:
            m["file"].write_text(original.replace(m["old"], m["new"]))
            code, out = run_tests()
        finally:
            m["file"].write_text(original)
        failed = failed_tests(out)
        hit = all(t in failed for t in m["must_fail"])
        ok &= hit and code != 0
        print(f"mutation: {m['name']}: exit {code}: {summary(out)}")
        print(f"  failed: {', '.join(sorted(failed)) or 'none'}")
        print(f"  expected red: {', '.join(m['must_fail'])}: {'yes' if hit else 'NO'}")
    code, out = run_tests()
    print(f"restored: exit {code}: {summary(out)}")
    ok &= code == 0
    print("mutation check:", "passed" if ok else "FAILED")
    return 0 if ok else 1


def _restore_on_terminate(_signum, _frame):
    """A cancel or a job timeout sends SIGTERM, which would skip the ``finally`` that puts the broken
    file back. Turning it into an exit runs the restore."""
    sys.exit(143)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, _restore_on_terminate)
    sys.exit(main())
