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

## Review round 2: red first

Two reviews of 3c358db (Sonnet; the Opus stand-in) and the orchestrator's extras. The tests were written first, in two sets, each run on the Mac Gradle lane (`:app:testDebugUnitTest` limited to the Bot Chat tests and `OutboxLeaseTest`) before its fix.

Set 1, at c7c1a57 (compile stubs only): 31 tests, 11 failed, each for the reason it names:

```
BotChatOutboxTest > a send the busy session's owner may have taken is marked forwarded and never sent again: expected FORWARDED, was NOT_SENT
BotChatModelTest > a send the busy session's owner may have taken offers no retry, and its stored copy replaces it: expected Forwarded, was NotSent(...SESSION_OWNER_UNCONFIRMED...)
BotChatModelTest > a send accepted before the screen opened never shows as sending, even outside the newest page: expected 0, was 1
BotChatModelTest > a forwarded send stored under a row id shows once, as stored: expected [Stored], was [Stored, Sending]
BotChatModelTest > a send accepted while the screen is open shows without Sending until the session is read again: expected [Stored], was [Sending]
BotChatModelTest > a send is handed to the system as it is queued: expected 1, was 0
BotChatModelTest > a stream that drops before any event reconnects without after: was [null, StreamCursor(ep1, 0)]
BotChatModelTest > a second resync in a row waits before reconnecting: no tight loop, expected 2, was 3
OutboxLeaseTest > stopping the app schedules a delivery for a Bot Chat send waiting on its own: expected 1, was 0
BotChatScreenTest > the other bot's name is readable in light and dark: contrast 2.80 on the light background
BotChatScreenTest > Burooj's sends show on their way, ...: no 'Passed on while Otto was busy. ...' line
```

Set 2, the Opus stand-in's blockers, at 03d95f6 with set 1's fixes and compile stubs only (`run()` split into `deliverWhileShown()` and a public `follow()`, behaviour unchanged): 36 tests, 4 failed. The compaction test already passed there: set 1's fix (a send taken before a history read is never shown from the outbox) covers it.

```
BotChatModelTest > Burooj's ask stays above the reply that answers it: was [Librarian says Friday., Ask Librarian.]
BotChatModelTest > following stops and starts again from the last event seen: connected expected false, was true
BotChatModelTest > a backend that stays down is handed to the system once per outage, not on every retry: expected 2, was 5
BotChatScreenTest > the stream closes when the app goes to the background and reopens when it comes back: open streams after stop expected 0, was 1
```

The first targeted run of the fixes (e4f210e: 36 tests, 3 failed) found three test bugs, not fix bugs: the refusal test still expected Sending after a retry the backend took (it now shows as said); the compaction test counted the fixture's own `c_ask`; the lifecycle screen test used the JDBC database, which Robolectric can't load. Fixed in c598d9c; the targeted run there: 36 tests, 0 failed.

## Green

- After merging #1 (wave 2C's shell and theme) at b7071f9: the Bot Chat tests, the home's (`BotListSemanticsTest`, `ShellScreenshotTest`, the new `BotListBotChatTest`), `OutboxLeaseTest`, `RadioGraphOpenTest` and the notification tests: 73 tests, 0 failed. Screenshots retaken there; the only change is #1's bolder title.
- After the T-274 cut, ported and merged with the new main, full lane on the Mac Gradle lane at b8083de: app 692, call 161, speech 17 tests, 0 failed, 0 skipped; `assembleDebug` BUILD SUCCESSFUL. The Bot Chat tests and `OutboxLeaseTest` ran first on their own, green.
- Round 2, full lane on the Mac Gradle lane at c598d9c (`:app:testDebugUnitTest :call:test :speech:testDebugUnitTest :app:assembleDebug`): app 670, call 161, speech 17 tests, 0 failed, 0 skipped; BUILD SUCCESSFUL. Screenshots retaken there: the forwarded line, and the other bot's label in its new light-mode colour.
- Full lane on the Mac Gradle lane at e70357e (`:app:testDebugUnitTest :call:test :speech:testDebugUnitTest :app:assembleDebug`): app 655, call 161, speech 17 tests, 0 failed, 0 skipped; BUILD SUCCESSFUL. Daytona was blocked by stale jobs.
- After the layout fix (cbd52e5, only the screen and its tests changed): `BotChatScreenTest` and `BotChatScreenshotTest`, 6 tests, 0 failed.
- Screenshots: `bot-chat-light.png`, `bot-chat-dark.png` (Robolectric, `w400dp-h900dp-xhdpi`).
- Not run: on the phone (no ADB, phone off Wi-Fi); criterion 7 (needs Burooj).
