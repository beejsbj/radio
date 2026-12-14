# T-267: one Radio message reached a busy bot five times

## Cause

Burooj sent "maybe ask librarian?" to Otto once, at about 04:43Z on 2026-12-14. Otto got it five times under one id, and each copy "↪ Redirected" Otto's running work.

1. **Otto is busy, in interrupt mode.** Hermes Agent's busy-session handler (`gateway/run_busy.py`, `_handle_active_session_busy_message`) admits the message (`event._bot_loop_admitted = True`) and redirects the running turn onto it (`_redirect_active_turn`). It never marks the event accepted: `handle_message` set `_gateway_accepted = False` on entry, and only the queue path sets it back to `True`.
2. **The plugin read that as "dropped".** `CockpitAdapter.send_text` answered the phone `503 not_accepted` ("send it again") and wrote no log row, so `UNIQUE (bot, message_id)` never had a chance to deduplicate anything.
3. **The phone did as told.** The outbox retries a retryable 503 with the same id after 1, 2, 4, 8 s (`OutboxRunner`, T-228). Each copy reached the busy handler and redirected the bot's work again.

Evidence, from the gateway log (`~/.hermes/logs/gateway.log`, counts and timestamps only; the log has no message ids or content, and times are EST, 04:43Z = 23:43):

| time (EST) | "cockpit: the gateway did not take a message for bot otto" |
|---|---|
| 23:43:04.294 | copy 1 |
| 23:43:04.418 | copy 2 (the background worker and the in-app runner, 0.1 s apart) |
| 23:43:05.417 | +1 s |
| 23:43:07.534 | +2 s |
| 23:43:11.675 | +4 s |
| 23:43:19.764 | +8 s |
| 23:43:24.526 | next attempt |

The 1, 2, 4, 8 s gaps are the outbox's backoff. Nothing else in the log for that minute came from the cockpit adapter.

Not the cause: the app's 60 s read timeout (the answers came back at once, as 503s) and a cancelled handler (aiohttp 3.14 does not cancel a handler when the client disconnects).

## Fix

`plugin/cockpit/adapter.py`: a message the busy handler admitted (`_bot_loop_admitted`) counts as taken, like one marked `_gateway_accepted`. It is echoed and logged, so a repeat is answered from the log as a duplicate (`202`, `duplicate: true`) and never reaches the gateway again. A message the gateway turned away before admitting it (an unauthorized user, the bot-loop budget) is still a 503 and is retried.

`docs/contract/v0.md`: the 503 row says a redirected or steered message counts as accepted.

**Choices to know about (reversible):**
- **A restart drain is not "taken" (round 2, Opus's finding 1).** `_bot_loop_admitted` means the message passed authorization and the bot-loop budget, not that anything was done with it. In interrupt mode a draining gateway drops an admitted message with a "restarting" notice, so while the runner's `_draining` flag is set the adapter answers 503 as before: Radio retries, with a few "restarting" notices, until the restart ends, and the message is delivered once after it. Test: `test_a_busy_bot_that_is_draining_for_a_restart_has_not_taken_the_message_so_it_is_sent_again` (red before the change: `202, 202` while draining).
- **A muted bot is answered accepted.** The gateway drops its messages on purpose, and a 503 would be retried for ever.
- **Known, rare, left alone:** a busy queue at its cap (32 waiting) also drops an admitted message silently, and is answered accepted. It needs 32 pending follow-ups.
- `shortcut:` the adapter reads two private markers of Hermes Agent's event and its runner's `_draining`; the drift test pins only that the busy handler still sets `_bot_loop_admitted`, by source text, so it is a tripwire for a removed marker and not for a new drop path added after it. The day Hermes Agent marks a redirect accepted itself, the second marker can go.
- **The app criterion is closed by argument, not by a red test.** The app did what a 503 said ("send it again", same id); `OutboxRetryTest` pins its half and passes on main too.

No change to Hermes Agent.

## Proof

| Criterion | Evidence |
|---|---|
| Cause found, with evidence | above |
| The plugin hands a given `(bot, message_id)` to Hermes Agent once, concurrently and in sequence; repeats get the first's success answer | `test_a_message_to_a_busy_bot_reaches_the_gateway_once_however_often_it_is_sent[one after another / all at once]` (5 sends each, the gateway's handler ran once, one `202` and four `202 duplicate`, one history row). **Red on main** (bjslab): both fail with five `503 not_accepted`, and the log shows five "did not take a message" warnings. |
| A message the gateway turned away is still retried | `test_a_message_the_busy_handler_never_admitted_is_still_not_taken` (green on main and now) and the existing `test_a_message_the_gateway_drops_is_not_recorded_so_the_retry_reaches_the_bot` |
| Hermes Agent still sets the marker the adapter reads | `test_hermes_agents_busy_handler_still_marks_the_messages_it_admits` (reads Hermes Agent's source; goes red if an update removes it) |
| The phone does not re-send what the backend answered, and does re-send what failed | `OutboxRetryTest` (a send answered after 50 s is sent once; a dropped connection and a `503` are retried under the same id, nothing lost). **These pass on main too, by design:** the app was doing what the plugin's 503 told it. They pin the phone's side. |
| On the phone, a message to a busy bot reaches it once | **proof: human**, `not run` (the phone is another agent's tonight). Recipe below. |

### proof: human (Burooj)

1. Update the gateway to this build (the deploy installs the plugin).
2. Start something long with Otto (a task that runs tools for a minute).
3. While it is working, send one message from Radio ("maybe ask librarian?").
4. Look at Otto's side: it shows **one** "↪ Redirected", not several, and the reply answers the message.
5. In `~/.hermes/logs/gateway.log` there should be no "the gateway did not take a message for bot otto" line for it.

Where each run ran: plugin tests on bjslab (scratch clone, `cockpit resources run --profile local-small`, deleted afterwards) and on the Mac (`plugin/test.sh`); Gradle on the Mac lane (`radio-mac-gradle`).
