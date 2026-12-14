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
