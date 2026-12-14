# Red runs: each test broken on purpose, or run against origin/main (7c774fa)

Made with a throwaway worktree per mutation (`git worktree add` at the branch head, one line replaced, the named tests run with plugin/test.sh on the Mac, Hermes Agent 1432f26).

```
### c1-lists-every-bot: plugin/cockpit/botchat.py
    - return bot_id if await self.link.find(bot_id) is not None else None
    + return bot_id
    FAILED cockpit/tests/test_botchat.py::test_the_bot_list_says_which_bots_have_a_bot_chat_and_radio_makes_none
### c2-other-bot-unlabelled: plugin/cockpit/botchat.py
    - elif (signed := _FROM_BOT.match(text)) is not None:
    + elif (signed := None) is not None:
    FAILED cockpit/tests/test_botchat.py::test_history_comes_from_the_session_with_each_message_labelled_by_who_sent_it
    FAILED cockpit/tests/test_botchat.py::test_the_stream_carries_new_messages_in_the_session_once_each_labelled
### c3-no-duplicate-check: plugin/cockpit/server.py
    - earlier = await hub.log.user_message(stream, client_message_id)
    + earlier = None
    FAILED cockpit/tests/test_botchat.py::test_five_copies_of_a_message_reach_the_bot_chat_once[one after another]
    FAILED cockpit/tests/test_botchat.py::test_five_copies_of_a_message_reach_the_bot_chat_once[all at once]
### c3-no-claim: plugin/cockpit/server.py
    - done = await _claim(key, (text, ()))
        if done is None:
            return _conflict()
        try:
            if supplied_key:
    + done = asyncio.get_running_loop().create_future()
        try:
            if supplied_key:
    FAILED cockpit/tests/test_botchat.py::test_five_copies_of_a_message_reach_the_bot_chat_once[all at once]
### c5-never-hides: plugin/cockpit/botchat_link.py
    -         except Exception:
            return module
    +         except Exception:
            return None
### c5-hidden-check-off: plugin/cockpit/botchat_link.py
    -         problem = missing()
    +         problem = None
    FAILED cockpit/tests/test_botchat_hermes.py::test_a_hermes_agent_missing_an_internal_hides_bot_chat_and_nothing_fails
### c5-drift-machinery: plugin/cockpit/botchat.py
    - MACHINERY_KINDS = frozenset({"internal_notification", "process_complete", "async_delegation_complete"})
    + MACHINERY_KINDS = frozenset({"internal_notification", "process_complete"})
    FAILED cockpit/tests/test_botchat_hermes.py::test_the_machinery_rows_radio_labels_as_notices_are_the_gateways
### c6-text-in-log: plugin/cockpit/botchat.py
    - logger.info("cockpit: submitted a message into %s's Bot Chat", bot_id)
    + logger.info("cockpit: submitted %r into %s's Bot Chat", text, bot_id)
    FAILED cockpit/tests/test_botchat.py::test_no_bot_chat_text_reaches_the_logs
### c5-never-hides: plugin/cockpit/botchat_link.py
    -         except Exception:
            return module
    +         except Exception:
            return None
    FAILED cockpit/tests/test_botchat_hermes.py::test_a_hermes_agent_missing_an_internal_hides_bot_chat_and_nothing_fails[a module moved]
```

## The Bot Chat tests on origin/main (with only botchat.py and the test file copied in)

```
E   KeyError: 'bot_chat'
E   KeyError: 'bot_chat'
E       AssertionError: assert {('nobody', 4... 'not_found')} == {('nobody', 4...no_bot_chat')}
E         ('rose', 404, 'not_found')
E         ('nobody', 404, 'not_found')
E         ('rose', 404, 'no_bot_chat')
E         ('nobody', 404, 'unknown_bot')
E       assert 404 == 200
E       KeyError: 'next_before'
E       AssertionError: assert (404 == 200)
E        +  where 404 = <ClientResponse(http://127.0.0.1:55702/cockpit/v0/bots/otto/bot-chat/events?after=0) [404 Not Found]>\n<CIMultiDictProx...rset=utf-8', 'Content-Length': '56', 'Date': 'Mon, 14 Dec 2026 15:19:10 GMT', 'Server': 'Python/3.11 aiohttp/3.14.1')>\n.status
E       assert (False, False) == (True, False)
E       assert [404, 404, 404, 404, 404] == [202, 202, 202, 202, 202]
E         At index 0 diff: 404 != 202
E       assert [404, 404, 404, 404, 404] == [202, 202, 202, 202, 202]
E         At index 0 diff: 404 != 202
E       assert (404 == 503)
E       assert (404 == 202)
E       AssertionError: assert ('not_found' == 'bad_request'
E         + not_found)
E       AssertionError: assert ('not_found' == 'bad_request'
E         + not_found)
E       AssertionError: assert ('not_found' == 'bad_request'
E         + not_found)
E       AssertionError: assert ('not_found' == 'too_long'
E         + not_found)
FAILED cockpit/tests/test_botchat.py::test_the_bot_list_says_which_bots_have_a_bot_chat_and_radio_makes_none
FAILED cockpit/tests/test_botchat.py::test_a_backend_that_cannot_reach_bot_chats_lists_none_and_answers_no_bot_chat
FAILED cockpit/tests/test_botchat.py::test_a_bot_without_a_bot_chat_and_an_unknown_bot_are_404s
FAILED cockpit/tests/test_botchat.py::test_history_comes_from_the_session_with_each_message_labelled_by_who_sent_it
FAILED cockpit/tests/test_botchat.py::test_history_pages_by_position - KeyErr...
FAILED cockpit/tests/test_botchat.py::test_the_stream_carries_new_messages_in_the_session_once_each_labelled
FAILED cockpit/tests/test_botchat.py::test_the_watcher_stops_when_nobody_listens
FAILED cockpit/tests/test_botchat.py::test_five_copies_of_a_message_reach_the_bot_chat_once[one after another]
FAILED cockpit/tests/test_botchat.py::test_five_copies_of_a_message_reach_the_bot_chat_once[all at once]
FAILED cockpit/tests/test_botchat.py::test_a_send_the_gateway_dropped_is_tried_again_under_the_same_submission_id
FAILED cockpit/tests/test_botchat.py::test_the_same_id_with_other_text_is_a_conflict_and_ids_are_kept_apart_from_the_radio_conversation
FAILED cockpit/tests/test_botchat.py::test_a_bad_bot_chat_message_is_refused_before_anything_is_sent[body0-bad_request]
FAILED cockpit/tests/test_botchat.py::test_a_bad_bot_chat_message_is_refused_before_anything_is_sent[body1-bad_request]
FAILED cockpit/tests/test_botchat.py::test_a_bad_bot_chat_message_is_refused_before_anything_is_sent[body2-bad_request]
```

## A message stored while the watcher's link was down (review fix)

The new test, run against the botchat.py from before the fix:

```
FAILED cockpit/tests/test_botchat.py::test_a_message_stored_while_the_link_was_down_still_reaches_a_client_listening_all_along
```

## Round 2 (review of f946222): the new tests on the pre-fix code

The round-2 test files copied onto the merge of `origin/main` (before any fix), with only a bare `Refused` type added to `botchat.py` so they import. `plugin/test.sh -k botchat` on the Mac, Hermes Agent 1432f26: 23 failed. The new tests that pass there are guards (a lost answer stays a retryable 503; `draining` stays a 503) and drift pins on Hermes Agent itself.

```
test_botchat.py::test_a_message_stored_just_after_the_client_read_history_still_reaches_the_stream
test_botchat.py::test_a_client_reconnecting_with_after_gets_what_was_stored_while_no_one_listened
test_botchat.py::test_a_stream_whose_watcher_cannot_read_the_session_is_a_503_before_it_starts
test_botchat.py::test_a_send_the_watcher_sees_before_the_gateway_answers_is_echoed_once
test_botchat.py::test_a_send_whose_answer_was_lost_after_the_row_was_stored_is_accepted_once
test_botchat.py::test_a_send_that_failed_unseen_is_published_when_its_row_turns_up
test_botchat.py::test_the_stream_follows_a_bot_chat_hermes_agent_replaced_mid_follow[replaced]
test_botchat.py::test_the_stream_follows_a_bot_chat_hermes_agent_replaced_mid_follow[renamed aside, then a new one]
test_botchat.py::test_a_refusal_for_good_is_a_4xx_and_only_a_passing_one_is_a_503[refusal0-422-bot_chat_refused]
test_botchat.py::test_a_refusal_for_good_is_a_4xx_and_only_a_passing_one_is_a_503[refusal1-422-bot_chat_refused]
test_botchat.py::test_a_refusal_for_good_is_a_4xx_and_only_a_passing_one_is_a_503[refusal2-409-idempotency_key_conflict]
test_botchat.py::test_closing_bot_chats_stops_every_watcher_and_waits_for_it
test_botchat.py::test_a_failed_lookup_logs_no_traceback
test_botchat.py::test_a_reader_a_whole_buffer_behind_is_dropped_and_the_epoch_changes
test_botchat_hermes.py::test_the_gateways_passing_refusals_are_the_ones_radio_retries
test_botchat_hermes.py::test_a_gateway_refusal_names_only_its_reason_and_says_whether_it_is_for_good[permission_denied-True]
test_botchat_hermes.py::test_a_gateway_refusal_names_only_its_reason_and_says_whether_it_is_for_good[invalid_params-True]
test_botchat_hermes.py::test_a_gateway_refusal_names_only_its_reason_and_says_whether_it_is_for_good[admission_conflict-True]
test_botchat_hermes.py::test_a_gateway_refusal_names_only_its_reason_and_says_whether_it_is_for_good[draining-False]
test_botchat_hermes.py::test_a_gateway_refusal_names_only_its_reason_and_says_whether_it_is_for_good[session_busy-False]
test_botchat_hermes.py::test_the_link_asks_the_gateway_to_refuse_it_during_a_restarts_wait
test_botchat_hermes.py::test_the_watch_ends_when_the_bot_chat_is_no_longer_the_one_it_follows[after a change]
test_botchat_hermes.py::test_the_watch_ends_when_the_bot_chat_is_no_longer_the_one_it_follows[on a quiet poll]
```

A self-review after that run found that a queue sized to the replay buffer alone would drop a client handed a full replay (`after=0`, as every client reconnects after a new epoch) at the next event, and loop. With the queue at that size, `test_a_client_handed_a_full_replay_is_not_dropped_by_the_next_event` fails (1 failed); at twice it, it passes.

## Round 3

The round-3 tests written first, run on round 2's code (79cbaf6 merged with `origin/main`) before any fix. `plugin/test.sh -k botchat` on the Mac, Hermes Agent 1432f26: 22 failed. Some of the hub tests fail first on the new `bounded` argument; the mutation below shows their epoch assertions are what holds.

```
test_botchat.py::test_a_bot_chat_reader_a_whole_buffer_behind_is_dropped_alone_and_the_epoch_stays
test_botchat.py::test_a_radio_reader_far_behind_is_kept_as_before
test_botchat.py::test_a_bot_chat_client_reconnecting_from_a_seq_the_buffer_no_longer_holds_is_told_to_resync
test_botchat.py::test_a_bot_chat_backlog_resyncs_only_that_stream_and_the_radio_epoch_stays
test_botchat.py::test_every_stream_a_new_watcher_serves_waits_for_its_first_snapshot
test_botchat.py::test_a_send_whose_id_looks_like_a_row_id_hides_no_row
test_botchat.py::test_a_refusal_is_logged_with_its_traceback_and_no_content
test_botchat.py::test_a_client_handed_a_full_replay_is_not_dropped_by_the_next_event
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[runtime_draining, a restart's after-turn wait]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[runtime_draining, the authority retiring or the runner draining]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[runtime_draining, the profile still starting]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[runtime_retired]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[storage_unavailable, a store failure]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[storage_unavailable, a resume overtaken]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[queue_full]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[stale_epoch]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[stale_generation]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[revision_conflict]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[not_found: the session moved between Radio's lookup and the resume; the retry looks it up again]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[SESSION_OWNER_BUSY, a turn running (free-text message, reason in data)]
test_botchat_hermes.py::test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[a reason this Radio has never seen]
test_botchat_hermes.py::test_a_gateway_refusing_the_socket_itself_is_a_passing_failure
```

Passed before the fix, kept as pins: the refusal frames already for good, the frame with no message at all (it was already `request_failed`, a 503), the source-line drift pin, and `test_a_send_stored_before_any_stream_opened_is_not_kept_pending`. That last one is round 2's review finding "a pending entry already in the first baseline stays until the cap": the first snapshot's loop already clears it, and the test pins that.

Mutations after the fix:

- The epoch changed again on a drop (`hub._drop`): `test_a_bot_chat_reader_a_whole_buffer_behind_is_dropped_alone_and_the_epoch_stays` and `test_a_bot_chat_backlog_resyncs_only_that_stream_and_the_radio_epoch_stays` fail.
- `ready` not cleared when a stream starts a watcher: `test_every_stream_a_new_watcher_serves_waits_for_its_first_snapshot` fails.

## Round 4

Written first and run on 1aa72e0, `plugin/test.sh -k "after_it_let_some_go or loses_the_session or traceback_once"` on the Mac: 2 failed.

```
test_botchat.py::test_opening_from_the_start_still_replays_what_the_buffer_holds_after_it_let_some_go  (StreamDropped: after=0 was told to resync)
test_botchat.py::test_a_refusal_the_watcher_keeps_meeting_logs_its_traceback_once  (4 tracebacks, not 1)
```

`test_a_watcher_that_loses_the_session_makes_a_stream_joining_it_wait[no Bot Chat any more / refused / unreachable]` pins round 3's code, so it passed on 1aa72e0. Mutations after the fix:

- Each of the watcher's three `ready.clear()` calls removed: all three cases fail.
- The resync check back to `after is not None` (so `after=0` counts): the `after=0` test fails.
