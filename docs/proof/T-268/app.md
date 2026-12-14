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

## Red first: Try again squeezed to nothing

The first screenshots (`w400dp-h900dp-xhdpi`) showed a refused message's "Try again" with no width beside its long reason, and the reason pushed well below the bubble. The screen test still passed, because it checked only that the node existed, and at its own density and height the button shows. With the screenshot test asked to check the button is visible and at least 40 dp wide before the picture: 2 tests, 2 failed (`Actual width is 5.0.dp, expected at least 40.0.dp`). The reason and the button are now stacked, not side by side.

## Green

- Full lane on the Mac Gradle lane at 9ddffc6 (`:app:testDebugUnitTest :call:test :speech:testDebugUnitTest :app:assembleDebug`): app 655, call 161, speech 17 tests, 0 failed, 0 skipped; BUILD SUCCESSFUL. Daytona was blocked by stale jobs.
- After the layout fix (6e49750, only the screen and its tests changed): `BotChatScreenTest` and `BotChatScreenshotTest`, 6 tests, 0 failed.
- Screenshots: `bot-chat-light.png`, `bot-chat-dark.png` (Robolectric, `w400dp-h900dp-xhdpi`).
- Not run: on the phone (no ADB, phone off Wi-Fi); criterion 7 (needs Burooj).
