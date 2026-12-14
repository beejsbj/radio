# A Bot Chat is read from its Hermes Agent session

An exception to ADR 0004, made for T-268. Each bot has one Hermes Agent session titled exactly "Bot Chat". It is the only session where the bot has `message_agent`, so it is where Burooj can ask Otto to ask the Librarian. Radio shows it as one more conversation per bot, and reads its history and its changes from that session, through the gateway's own client protocol (the WebSocket that Hermes Desktop and the Webapp use). Burooj's messages are submitted into it the same way. Radio does not copy it into `history.db`.

Reasons:

- The session *is* the conversation. Burooj talks in it from the Desktop and the Webapp, and other bots deliver into it. A copy in Radio's log would fork it: what was said elsewhere would be missing, and Radio's copy would drift.
- The title is the session's identity, and Hermes Agent keeps it continuous itself: compaction moves its tip along a lineage, and the title stays. ADR 0004's worry, a session that resets and splits the thread, is the other way round here.
- Sends stay exactly once: Radio's claim on `(bot, client_message_id)`, the same one T-267 relies on, answers a retry before it reaches the gateway, and the gateway's own idempotency key (`submission_id`, made from the same id) makes a retry that does reach it the same admission.

What Radio keeps: only Burooj's own Bot Chat sends (id and text, under `<bot>/bot-chat` in `history.db`), for the duplicate answer. Nothing a bot says in a Bot Chat is written there or pushed.

What Radio never does: create a Bot Chat (Hermes Agent renames a plugin-made one aside, as "Bot Chat (cockpit …)"), resume one by its title, or rename one. A bot without one shows none.

Consequences:

- The plugin depends on Hermes Agent internals that are not its plugin API: the session store's reader, gateway discovery, the gateway's ticket and WebSocket client, and the shapes of `session.resume` and `prompt.submit`. A drift test pins each (`plugin/cockpit/tests/test_botchat_hermes.py`). When one is missing, Radio hides Bot Chat rather than failing.
- A history page is the session's current segment, as the gateway hands it to its clients: rows from before a compaction are not served. Replies arrive whole, not as streaming partials. Both are `shortcut:` notes in `plugin/cockpit/botchat.py`.
- Bot-to-bot turns follow Hermes Agent's own rules: a hop limit of 4 and its duplicate guard. One ask from Burooj can start turns he did not type, billed to each bot's own provider.
- A Bot Chat's position numbers are the session store's row ids, and its `log_id` names the Bot Chat, so they never mix with the Radio conversation's.
- Reading is not free of side effects in Hermes Agent, though it never starts a turn: each `session.resume` attaches a viewer, which fires the gateway's session-open hooks and cancels a pending viewer close. An open Radio stream holds one such attachment per bot. An attached viewer never held a restart: the gateway's idle check counts running work (turns, crons, workers, side agents), never viewers, so `restart-gateway.sh` finds the gateway idle with a Radio stream open. The link also asks the gateway to refuse it during a restart's after-turn wait (`refuse_restart_wait`, what `outside_restart_wait()` does). That is defensive, and it has a cost: during the wait, which lasts as long as the turn holding the restart, Radio can neither read nor send in a Bot Chat (a 503 the app retries), including the very turn the wait is for.
- Accepted risk: Radio trusts the title alone. A "Bot Chat" that Hermes Agent would itself displace (one an API client or a messaging platform made) is shown as the bot's Bot Chat until Hermes Agent renames it aside, and in it the bot has no `message_agent`. Telling them apart needs the gateway's own authority (`gateway/session_bot.displaceable_bot_chat`), which a plugin can't reach. The cost is a confusing conversation, not money; the stream follows the real one once Hermes Agent replaces it. The store keeps titles unique, so there are never two.

To reverse: drop the Bot Chat routes and the `bot_chat` field from `GET /bots`. The Radio conversation does not change.
