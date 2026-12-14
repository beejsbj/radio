# Contract v0 fixtures

Both sides of contract v0 test against these files: the plugin's tests (`plugin/cockpit/tests/`) and the app's unit tests (`app/app/src/test/`).

There are two kinds:

- **Scripted** (every file without a `captured-` prefix). The plugin's tests write these with `COCKPIT_RECORD_FIXTURES=1 plugin/test.sh`, by driving the real adapter and HTTP surface with a scripted gateway. They pin the plugin's exact output, so a change to it shows up as a diff here. `stream-otto-reply.*` is a scripted three-partial reply, not Hermes Agent's own output.
- **Captured** (`captured-*.sse`). These are real event streams from the live plugin on bjslab, saved byte for byte. They show what Hermes Agent actually sends, such as its `▉` streaming cursor and how it splits a reply into partials. The plugin's tests check that they still keep the contract; nothing rewrites them.

`captured-otto-count-to-twenty.sse` was captured on 2026-12-13 at 09:01 UTC, with a throwaway device key that was revoked straight afterwards:

```sh
RAW_OUT=captured-otto-count-to-twenty.sse plugin/proof/ask-bot.sh KEY_FILE otto "count from one to twenty in words, one per line"
```

Otto's reply arrived as six growing partials, then `message.completed`.

The `bot-chat-*`, `no-bot-chat.json` and `stream-bot-chat.sse` fixtures (T-268) are scripted from stub Bot Chat sessions (`plugin/cockpit/tests/test_botchat.py`), whose rows are made up, never read from a real session.
