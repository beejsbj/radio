# T-224 round 4: Opus re-check of 3c5a10e (review 6323586558)

| Finding | Fix | Test | Red evidence |
|---|---|---|---|
| Blocker: the call watcher stopped the service in `onCreate`, before `startForeground` (Android crashes the app, and the call with it) | the watcher starts at the end of `onStartCommand`, after `goForeground` | `PushHandlerVoiceTest`: a tap during a call is not stopped in `onCreate`, then stops after going foreground; a call found by the watcher stops the service only after it went foreground | `red.txt`: both failed on 3c5a10e's code |
| One line: a hush during the bot's voice lookup didn't stop that reply | `ReplyPlayer` re-checks the epoch after `voiceFor`, before marking the reply as playing | `ReplyPlayerTest` "a reply hushed while its voice is looked up is not spoken" (Opus's probe, adopted) | `red.txt`: failed (`expected [] but was [r1]`) |

`red.txt`: 3 of 20 failed before the fix. Two of my own first attempts at new tests failed for the wrong reason (a last assertion that read a notification the stop had removed; a test that did not compile); they were fixed and their logs trimmed from the PR.

## Every way the service can stop, and what comes before it

All in `ReplyPlaybackService.kt`; `stopNow()` (= `stopForeground(REMOVE)` + `stopSelf()`) is the only caller of `stopSelf`, and nothing calls `stopService` on it.

1. `onStartCommand`, intent isn't a play request: `goForeground` is the first thing in `onStartCommand`, so it is before this.
2. `onStartCommand`, a call is running (the round-2 refusal): after `goForeground`.
3. The player's `onIdle` (queue empty, including the models-missing case): the player is made after `goForeground`.
4. The call watcher (`watchForCalls`): started at the end of `onStartCommand`, after `goForeground`. It was the one that broke this.
5. `onCreate`, `onBind`, `onDestroy`: none stops the service (`onDestroy` only closes the player and cancels the scope).

## Not checked

- Nothing ran on a phone. The crash is inferred from Android's source; the test checks the order Robolectric can see.
- `assembleDebug` was run before the last test-only edit; main code did not change after it.
- Keeping the speech models loaded on pause: its own follow-up ticket, as instructed.

## Added: Hydrogen's re-check (review 6324105695, of 523fee5)

| Finding | Fix | Test | Red evidence |
|---|---|---|---|
| The screen's own player kept speaking after `ON_STOP` | `hushWhenStopped(lifecycle)` hushes the screen's player on stop; the screen registers it. Replies a push started belong to the playback service and go on, as designed | `HushWhenStoppedTest` (hushed on stop and again after coming back, not on pause or start; not after removal) | `red-2-hydrogen.txt`: 3 of 8 failed (the two hush tests and pruning). |
| Does the call-start hush still fire while the activity is stopped? | Yes: the screen's watcher is a plain `LaunchedEffect` collecting `Calls.current`, not tied to the lifecycle, and a stopped activity keeps its composition. The stop hush has already silenced the player by then, and the live-reply watcher only runs while STARTED, so nothing new starts | not separately tested | n/a |
| Prune `heard_reply` | `markHeard` keeps the newest 500 rows per bot (by insertion order) | `VoiceReplyStoreTest` "the heard list is kept to the newest replies of each bot" | `red-2-hydrogen.txt` |
| An upgrade test from a database without `heard_reply` | the table is created with `IF NOT EXISTS` on every open, so no migration step was needed | `VoiceReplyStoreTest` "opening a database from before voice replies creates the heard table and loses nothing" | **passes without a change**: a guard, not a red test |

## After merging main (T-259, T-260; `b4976d7`)

One conflict, in `plugin/cockpit/adapter.py`: kept T-260's `/voice` guard and this branch's comment. Final runs on the merged tree: Mac `:app:testDebugUnitTest :call:test :speech:test` app 545, call 142, speech 12, 0 failures; `assembleDebug` OK; plugin on the Mac 408 passed, 1 skipped; plugin on bjslab, from a real clone with Hermes Agent, 409 passed (`plugin-tests-bjslab.txt`). The scratch folder and bundle on bjslab were deleted.


The PR's proof logs were trimmed at the reviewers' request: superseded green runs and failed attempts are gone. Kept: every red-evidence file, the final lane and `assembleDebug` log of the last round, each round's final lane log, and these notes. `final-gradle-tests.txt` and `assemble-debug.txt` here are the runs on the merged tree.
