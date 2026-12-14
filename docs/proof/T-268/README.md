# T-268, PR 1: the plugin attaches to each bot's Bot Chat and serves it over contract v0

Burooj's decision (2026-12-14, about 15:00Z): the plugin attaches to each bot's real "Bot Chat" session on bjslab, the way the Webapp does, and shows it to Radio as one more conversation per bot. This PR is the plugin and the contract (criteria 1, 2, 3, 5 and 6). The app is PR 2 (criteria 4 and 6); criterion 7 is Burooj's, on the phone.

## How it works

- **Found** read-only, by exact title, in each profile's session store (`botchat_link.find_in_store`, the same four lines as Hermes Agent's own `bots/live_delivery._bot_chat_tip`). Only session ids and titles are read.
- **Read, followed and sent to** over the gateway's own WebSocket client, as the Desktop and Webapp do: discover the profile's gateway, take a ticket from its private control socket, `session.resume` by id (the transcript, then the session's events), and `prompt.submit` with `submission_id` = `cockpit:<client_message_id>`, the gateway's own idempotency key. The gateway stores that id on the user row, which is how a stored row is matched to Radio's send exactly.
- **Never:** `session.create`, a resume by title, a rename. The fake client in `test_botchat_hermes.py` fails any other verb, and checks no call carries a title.
- `botchat.py` is Hermes-free (translation, paging, the watcher, sending); `botchat_link.py` holds every Hermes Agent internal (`REQUIRED`).

## Criteria

| # | Criterion | Proof | Result | Red evidence (`red.md`) |
|---|---|---|---|---|
| 1 | The bot list shows each bot's Bot Chat; none for a bot without one; the plugin never makes one | `test_the_bot_list_says_which_bots_have_a_bot_chat_and_radio_makes_none`, `test_a_bot_without_a_bot_chat_and_an_unknown_bot_are_404s`, `test_finding_a_bot_chat_reads_the_row_titled_bot_chat_and_resolves_its_tip`; fixtures `bot-chat-bots.json`, `bots.json` | passed (Mac, bjslab) | `c1-lists-every-bot`; on main: `KeyError: 'bot_chat'` |
| 1 | …on the live install | read-only lookup on bjslab with `find_in_store` over `profiles_to_serve`, titles only, no message read | **N of M served profiles have a Bot Chat, and the one without is the bot criterion 1 names**, matching the research note (the counts are on T-268, not in this public repo) | n/a |
| 2 | History and live events come from the session, each message labelled with its sender (Burooj, the bot, another bot, a notice) | `test_history_comes_from_the_session_with_each_message_labelled_by_who_sent_it`, `test_history_pages_by_position`, `test_the_stream_carries_new_messages_in_the_session_once_each_labelled`, `test_a_message_stored_while_the_link_was_down_still_reaches_a_client_listening_all_along`, `test_the_watcher_stops_when_nobody_listens`; fixtures `bot-chat-history.json`, `stream-bot-chat.sse` | passed | `c2-other-bot-unlabelled`; the reconnect test against the pre-fix watcher; on main: routes 404 |
| 3 | Burooj's message goes in exactly once, with T-267's dedupe; the title is unchanged; the session is the real Bot Chat | `test_five_copies_of_a_message_reach_the_bot_chat_once[one after another / all at once]` (5 sends: one submit, one row, one 202 and four `duplicate`, title still "Bot Chat", nothing created), `test_a_send_the_gateway_dropped_is_tried_again_under_the_same_submission_id`, `test_the_same_id_with_other_text_is_a_conflict_and_ids_are_kept_apart_from_the_radio_conversation`, `test_the_link_submits_once_with_the_gateways_idempotency_key_on_a_socket_that_resumed_the_session` | passed | `c3-no-duplicate-check`, `c3-no-claim`; on main: 404s |
| 5 | Every internal the plugin uses is pinned; when one is missing Bot Chat is hidden, not a crash | `test_this_hermes_agent_has_every_internal_the_bot_chat_link_uses` and the six shape pins in `test_botchat_hermes.py` (dial, store, verbs, `submission_id` on the stored row, `message_agent`'s signature, machinery kinds, event names); `test_a_hermes_agent_missing_an_internal_hides_bot_chat_and_nothing_fails[a name renamed / a module moved]`; `test_a_backend_that_cannot_reach_bot_chats_lists_none_and_answers_no_bot_chat` | passed on two Hermes Agent versions: the Mac's 1432f26 and bjslab's 750c82d | `c5-hidden-check-off`, `c5-drift-machinery`, `c5-never-hides` (this one survived the first run, which is why the "a module moved" case was added; it fails now) |
| 6 | No message content in logs; Bot Chat only behind the device key | `test_no_bot_chat_text_reaches_the_logs` (a marker string in history, a send, a failed send and a live message: in no log record at any level), `test_every_bot_chat_route_needs_the_device_key`, `test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good` (only the bounded reason code travels), `test_a_failed_lookup_logs_no_traceback` (whole records, tracebacks included) | passed | `c6-text-in-log`; round 2: the traceback test on the pre-fix code |
| 6 | …deploy check, status codes only | **not run**: deploying is the merge agent's. Recipe below. | not run | |
| 2 | **Round 2:** nothing missed when the stream opens or reconnects, one echo per send, a replaced Bot Chat followed | `test_a_message_stored_just_after_the_client_read_history_still_reaches_the_stream`, `test_a_client_reconnecting_with_after_gets_what_was_stored_while_no_one_listened`, `test_a_stream_whose_watcher_cannot_read_the_session_is_a_503_before_it_starts`, `test_a_send_the_watcher_sees_before_the_gateway_answers_is_echoed_once`, `test_a_send_whose_answer_was_lost_after_the_row_was_stored_is_accepted_once`, `test_a_send_that_failed_unseen_is_published_when_its_row_turns_up`, `test_the_stream_follows_a_bot_chat_hermes_agent_replaced_mid_follow[replaced / renamed aside, then a new one]`, `test_the_watch_ends_when_the_bot_chat_is_no_longer_the_one_it_follows[after a change / on a quiet poll]`, `test_closing_bot_chats_stops_every_watcher_and_waits_for_it` | passed | each fails on the pre-fix code (`red.md`, round 2) |
| 3 | **Round 3:** only a short list of refusals is for good; every other one, an unknown one included, is a 503 the app retries | `test_a_gateway_refusal_is_retried_unless_it_is_known_to_be_for_good[…]`: 21 refusal frames copied from Hermes Agent's source into `plugin/cockpit/tests/gateway_refusals.json`, each fed through Hermes Agent's own `GatewayClient` and `rpc_error` into the link (`runtime_draining` ×3, `runtime_retired`, `storage_unavailable` ×2, `queue_full`, `stale_epoch`, `stale_generation`, `revision_conflict`, `session_busy`, `not_found`, `SESSION_OWNER_BUSY` and an unknown reason are retried; `invalid_params`, `permission_denied`, `profile_mismatch`, `unknown_method`, `SESSION_OWNER_UNCONFIRMED` are 422; `admission_conflict` is 409); `test_each_refusal_frame_radio_is_tested_against_is_still_one_the_gateway_writes` (each frame's source line is still in Hermes Agent); `test_a_refusal_for_good_is_a_4xx_and_only_a_passing_one_is_a_503`; fixture `bot-chat-message-refused.json` | passed | round 3: 13 frames red on round 2's rule (`red.md`) |
| 3 | **Round 3:** a gateway refusing the socket itself (a restart's wait, a drain) is a 503, not a 500 | `test_a_gateway_refusing_the_socket_itself_is_a_passing_failure` (a real `websockets` `InvalidStatus` 403 on the dial, for a history read and a send) | passed | round 3 |
| 2 | **Round 3:** a slow Bot Chat reader resyncs alone; the Radio stream's epoch changes only on a restart | `test_a_bot_chat_backlog_resyncs_only_that_stream_and_the_radio_epoch_stays` (501 messages stored while no one listened, then a reconnect: that stream gets `stream.resync` and ends; the Radio stream, open throughout, still delivers; a new Radio stream and `GET /cockpit/v0` show the same epoch), `test_a_bot_chat_reader_a_whole_buffer_behind_is_dropped_alone_and_the_epoch_stays`, `test_a_bot_chat_client_reconnecting_from_a_seq_the_buffer_no_longer_holds_is_told_to_resync`, `test_a_radio_reader_far_behind_is_kept_as_before`, `test_a_client_handed_a_full_replay_is_not_dropped_by_the_next_event` | passed | round 3; mutation (the epoch changed on a drop again): the first two red |
| 2 | **Round 3:** every stream that starts a watcher waits for its first snapshot; a send's id can't hide a row | `test_every_stream_a_new_watcher_serves_waits_for_its_first_snapshot`, `test_a_send_whose_id_looks_like_a_row_id_hides_no_row`, `test_a_send_stored_before_any_stream_opened_is_not_kept_pending` | passed | round 3 (the last passed before the change too: see `red.md`) |
| 2 | **Round 4:** opening with `after=0` replays what the buffer holds, however many events came before; each way a watcher loses the session makes a joining stream wait | `test_opening_from_the_start_still_replays_what_the_buffer_holds_after_it_let_some_go`, `test_a_watcher_that_loses_the_session_makes_a_stream_joining_it_wait[no Bot Chat any more / refused / unreachable]` | passed | round 4 (`red.md`); mutations red |
| 6 | **Round 4:** a refusal the watcher keeps meeting logs its traceback once | `test_a_refusal_the_watcher_keeps_meeting_logs_its_traceback_once` | passed | round 4 |
| 6 | **Round 3:** a refusal is logged with its traceback, and still no content | `test_a_refusal_is_logged_with_its_traceback_and_no_content` | passed | round 3 |
| — | **Round 2:** the link asks the gateway to refuse it during a restart's wait (defensive: viewers never held a restart) | `test_the_link_asks_the_gateway_to_refuse_it_during_a_restarts_wait` (the fake dial: every ticket asks `refuse_restart_wait=True`), drift pin on `_session_ticket`'s parameter | passed against the fake only: **the gateway's behaviour in a live restart wait is not verified** | round 2 |
| — | Hermes Agent core untouched | `git -C ~/.hermes/hermes-agent status --short` on bjslab after the live lookup: 0 lines | passed | |

## Where it ran

- Mac: `plugin/test.sh`, Hermes Agent 1432f26 (Hermes-free and Hermes-backed tests).
- bjslab: a scratch clone (`git bundle` + `scp` into a throwaway directory, deleted afterwards), `cockpit resources run --profile local-small -- plugin/test.sh`, Hermes Agent 750c82d.
- The live check read only session ids and titles. No POST went to the live gateway, nothing was sent into a Bot Chat, and no session was created.

## Deploy check (merge agent, status codes and counts only)

After the plugin is deployed, with a throwaway key:

```sh
cd ~/.hermes/plugins && python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json issue t268-check --key-file /tmp/t268.key
B="$COCKPIT_URL/cockpit/v0"; H="Authorization: Bearer $(cat /tmp/t268.key)"
curl -s -o /dev/null -w '%{http_code}\n' $B/bots/otto/bot-chat/history              # 401: no key
curl -s -o /dev/null -w '%{http_code}\n' -H "$H" $B/bots/otto/bot-chat/history      # 200
curl -s -o /dev/null -w '%{http_code}\n' -H "$H" $B/bots/accountant/bot-chat/history # 404 (no_bot_chat)
curl -s -H "$H" $B/bots | python3 -c 'import json,sys; print(sum(b.get("bot_chat") is True for b in json.load(sys.stdin)["bots"]))'  # every served bot but the accountant
grep -c "Bot Chat is hidden" ~/.hermes/logs/gateway.log                              # 0
python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json revoke t268-check; rm /tmp/t268.key
```

Never POST to `bot-chat/messages` here: that starts a billed turn, and only Burooj does that.

## proof: human (criterion 7, after PR 2)

1. Open Otto's Bot Chat in Radio.
2. Say or type: "Ask the Librarian when the atlas is due."
3. Within a minute or two: Otto's ask, the Librarian's answer labelled "Librarian", then Otto's relay, all in Radio.
4. The same three appear in Otto's Bot Chat in the Webapp: one conversation, not a fork.

This starts three billed turns (Otto, the Librarian, Otto's relay), on each bot's own provider.

## Not verified

- **Restart:** that a live gateway, in a restart's after-turn wait, refuses the link's ticket and cuts its open socket. The link asks for it exactly as `outside_restart_wait()` does (a test checks the ask), and a refused handshake is a 503 (a test with a real `InvalidStatus`); the gateway side is read, not run (`gateway/run_api.py`, the ticket's `refuse_restart_wait`). The refusal is defensive, not what keeps a restart moving: the gateway's idle check counts running work, never attached viewers (`gateway/run_active_work_verb.py`), so a Radio stream never held a restart. Its cost: during the wait, Bot Chat can be neither read nor sent to.

- **Against a live gateway:** `session.resume`, `prompt.submit` and the event stream were exercised only through a fake client that keeps the gateway's shapes (pinned by the drift tests). Whether the plugin's ticket is accepted for a resume of a Bot Chat, and whether a bot's own gateway is reachable from inside the default gateway's process this way, rests on Hermes Agent's own `bots/live_delivery.py` doing the same from the same process (proven by T-204). The first deploy check above is the first live read.
- Whether the gateway's events name the session by its stored id (the link filters on it, as `hermes_cli/gateway_chat_view.py` does). If they don't, the watcher still sees every change on its 30-second poll.
