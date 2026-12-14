# Radio keeps its own conversation log, in the plugin's own file

The `cockpit` platform plugin records every message that crosses Radio's event stream in `history.db`, a SQLite file beside the device keys. The history route and the "have I already sent this?" check both read it, and the phone keeps its own copy of each conversation (T-210). It does not read the conversation back out of Hermes Agent's sessions.

Reasons:

- A Hermes Agent session resets, and Burooj's conversation with a bot must not split when it does. Radio has to own the thread to keep it continuous.
- The log has the same shape as the stream, so the phone merges one format. Reading sessions would mean translating a second one, through session modules (`persistence.conversation.*`) that need Hermes Agent's profile-scoped repositories and are not a plugin API we control.
- Sends must be exactly-once for as long as the message exists, not for 24 hours as in Hermes Agent's runs API, because the phone can be offline for days.

Rejected: reading Hermes Agent's session store (above); a log on the phone only, which a second device or a reinstall would lose and which could not tell the backend a message was already delivered; patching Hermes Agent's core (never, see the project rules).

Consequences:

- The log starts empty. Radio messages from before T-210 exist only in Hermes Agent's sessions, so older pages stop where the log begins. A one-time, read-only import is T-227; the `shortcut:` note in `plugin/cockpit/history.py` marks it.
- The text is held twice, in the log and in the bot's session. Anything that adds to a conversation later, such as a call's transcript (story 22), must write to both: through the hub (so it is in history and on the stream) and into the bot's session (so the bot knows it).
- History has no tombstones: a message deleted while a phone was offline stays on that phone until it is told. A reply cut off by a restart is closed at the text it reached.
- What Burooj says to the same bot in Telegram or on the web is not in the log.
- The log keeps each message's `kind` (`text` or `voice_turn`), so history and the stream say the same thing about a voice turn (T-232). The column arrived by an in-place migration that runs at every plugin start and changes nothing once applied; rows from before it read back as `text`. Bot messages are `text` today by habit, not by rule: T-224 will give the reply to a voice message a kind of its own, which needs a new column value and a T-224 decision.

To reverse: serve history pages from Hermes Agent's sessions, and keep in the plugin only the small table that remembers `client_message_id` against text. The route and its pages do not change, so the app does not.

Exception: a bot's Bot Chat is read from its Hermes Agent session, not kept in this log (`docs/adr/0006`, T-268).
