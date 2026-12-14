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
| 1 | …on the live install | read-only lookup on bjslab with `find_in_store` over `profiles_to_serve`, titles only, no message read | **9 profiles, 8 with a Bot Chat, `accountant` without**, matching the research note | n/a |
| 2 | History and live events come from the session, each message labelled with its sender (Burooj, the bot, another bot, a notice) | `test_history_comes_from_the_session_with_each_message_labelled_by_who_sent_it`, `test_history_pages_by_position`, `test_the_stream_carries_new_messages_in_the_session_once_each_labelled`, `test_a_message_stored_while_the_link_was_down_still_reaches_a_client_listening_all_along`, `test_the_watcher_stops_when_nobody_listens`; fixtures `bot-chat-history.json`, `stream-bot-chat.sse` | passed | `c2-other-bot-unlabelled`; the reconnect test against the pre-fix watcher; on main: routes 404 |
| 3 | Burooj's message goes in exactly once, with T-267's dedupe; the title is unchanged; the session is the real Bot Chat | `test_five_copies_of_a_message_reach_the_bot_chat_once[one after another / all at once]` (5 sends: one submit, one row, one 202 and four `duplicate`, title still "Bot Chat", nothing created), `test_a_send_the_gateway_dropped_is_tried_again_under_the_same_submission_id`, `test_the_same_id_with_other_text_is_a_conflict_and_ids_are_kept_apart_from_the_radio_conversation`, `test_the_link_submits_once_with_the_gateways_idempotency_key_on_a_socket_that_resumed_the_session` | passed | `c3-no-duplicate-check`, `c3-no-claim`; on main: 404s |
| 5 | Every internal the plugin uses is pinned; when one is missing Bot Chat is hidden, not a crash | `test_this_hermes_agent_has_every_internal_the_bot_chat_link_uses` and the six shape pins in `test_botchat_hermes.py` (dial, store, verbs, `submission_id` on the stored row, `message_agent`'s signature, machinery kinds, event names); `test_a_hermes_agent_missing_an_internal_hides_bot_chat_and_nothing_fails[a name renamed / a module moved]`; `test_a_backend_that_cannot_reach_bot_chats_lists_none_and_answers_no_bot_chat` | passed on two Hermes Agent versions: the Mac's 1432f26 and bjslab's 750c82d | `c5-hidden-check-off`, `c5-drift-machinery`, `c5-never-hides` (this one survived the first run, which is why the "a module moved" case was added; it fails now) |
| 6 | No message content in logs; Bot Chat only behind the device key | `test_no_bot_chat_text_reaches_the_logs` (a marker string in history, a send, a failed send and a live message: in no log record at any level), `test_every_bot_chat_route_needs_the_device_key`, `test_a_gateway_refusal_is_a_link_failure_that_names_only_its_code` | passed | `c6-text-in-log` |
| 6 | …deploy check, status codes only | **not run**: deploying is the merge agent's. Recipe below. | not run | |
| — | Hermes Agent core untouched | `git -C ~/.hermes/hermes-agent status --short` on bjslab after the live lookup: 0 lines | passed | |

## Where it ran

- Mac: `plugin/test.sh`, Hermes Agent 1432f26 (Hermes-free and Hermes-backed tests).
- bjslab: a scratch clone (`git bundle` + `scp`, `/mnt/server-ssd/BJsWorkspace/scratch/t268-impl-…`, deleted afterwards), `cockpit resources run --profile local-small -- plugin/test.sh`, Hermes Agent 750c82d.
- The live check read only session ids and titles. No POST went to the live gateway, nothing was sent into a Bot Chat, and no session was created.

## Deploy check (merge agent, status codes and counts only)

After the plugin is deployed, with a throwaway key:

```sh
cd ~/.hermes/plugins && python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json issue t268-check --key-file /tmp/t268.key
B=http://<bjslab tailnet address>:8643/cockpit/v0; H="Authorization: Bearer $(cat /tmp/t268.key)"
curl -s -o /dev/null -w '%{http_code}\n' $B/bots/otto/bot-chat/history              # 401: no key
curl -s -o /dev/null -w '%{http_code}\n' -H "$H" $B/bots/otto/bot-chat/history      # 200
curl -s -o /dev/null -w '%{http_code}\n' -H "$H" $B/bots/accountant/bot-chat/history # 404 (no_bot_chat)
curl -s -H "$H" $B/bots | python3 -c 'import json,sys; print(sum(b.get("bot_chat") is True for b in json.load(sys.stdin)["bots"]))'  # 8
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

- **Against a live gateway:** `session.resume`, `prompt.submit` and the event stream were exercised only through a fake client that keeps the gateway's shapes (pinned by the drift tests). Whether the plugin's ticket is accepted for a resume of a Bot Chat, and whether a bot's own gateway is reachable from inside the default gateway's process this way, rests on Hermes Agent's own `bots/live_delivery.py` doing the same from the same process (proven by T-204). The first deploy check above is the first live read.
- Whether the gateway's events name the session by its stored id (the link filters on it, as `hermes_cli/gateway_chat_view.py` does). If they don't, the watcher still sees every change on its 30-second poll.
