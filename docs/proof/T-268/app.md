# T-268 in the app (PR 2): proof

Criterion 4 (the app shows each bot's Bot Chat as its own conversation, labelled by sender) and the app half of criterion 6 (Bot Chat only behind the device key; no message text in the log).

## Red first: `stream.resync`

The tests were written first: `BotChatEvent.Resync` existed but was decoded and handled as `Other`. Mac Gradle lane, `:app:testDebugUnitTest` limited to the Bot Chat tests: 23 tests, 3 failed.

```
BotChatCodecTest > a stream told to resync says so FAILED
HermesBackendBotChatTest > a stream that ends with a resync hands it on, then ends FAILED
BotChatModelTest > a stream told to resync reconnects from nothing at once and reads history afresh FAILED
```

The first run of these tests (29 with the UI tests) failed 10. Seven of those were not the resync:

- Six model tests never ran the model: it runs in `backgroundScope`, which `advanceUntilIdle()` never waits for. They now use `runCurrent()` and `advanceTimeBy()`.
- One send test expected the id `c_ask`, but the plugin re-recorded `bot-chat-message-accepted.json` with `c_map` in round 2.
