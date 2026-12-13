# T-210 proof

Conversations stored on the phone. Everything ran on bjslab through the job queue on commit `67c281a` (the later commit `a30fb57` only adds a log line to the view model and was built and installed, not re-tested), except the two phone proofs, which were **not run**.

#3 has merged; this PR is rebased onto `main`. The PR #4 review fixes have their own proof: `review-fixes/README.md`. The table below is the original run on `67c281a`; its commit hashes no longer exist after the rebase.

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1a | Store test: opens from the local copy while the fake backend is unreachable | **Passed**, red first | `ConversationStoreTest › a conversation opens from the phone's copy while the backend is unreachable`. Red: `app-red.txt` (the old in-memory behaviour gave `[]`). Green: `app-final-run.txt`. Switching the behaviour off (the store drops its table on start) turns exactly this test red: `app-mutation-check.txt`. |
| 1b | On the S23+ in airplane mode, Otto opens with past messages (screenshot) | **Not run: phone locked, needs Burooj** | `phone-recipe.md`, "Proof 1". |
| 2a | Store test: send offline shows pending, delivered exactly once on reconnect | **Passed**, red first | `a message sent offline shows as pending and is delivered exactly once when signal returns`. Red: the old behaviour marked it `Failed` after one try (`app-red.txt`). Related, all green: the answer lost on the way back (delivered once), a queued message surviving an app restart, send order, a permanent refusal not blocking the next message. Mutations that turn them red: `app-mutation-check.txt`. |
| 2b | On the S23+: airplane mode on, send, off; the plugin's history shows the message once | **Not run: phone locked, needs Burooj** | `phone-recipe.md`, "Proof 2". The server half is covered by plugin tests: a retry after a restart and two requests in flight each reach the bot once. |
| 3 | Store test: live deltas and a later history page merge without duplicates | **Passed**, red first | `live deltas and a later history page merge without duplicates` (red: the old behaviour showed the partial copies twice, `app-red.txt`). Also: a stale page never undoes a completed message, a replayed stream changes nothing, older pages slot in order with equal timestamps, catch-up after a long absence fills the gap. |
| 4 | Plugin contract test for history pages passes | **Passed**, red first | `test_history_pages_walk_back_through_one_bots_conversation` and 11 more in `test_history.py`; red: `plugin-red.txt`; 33 passed with Hermes Agent present and 8 mutations each turning their test red: `plugin-final-run-and-mutations.txt`. Fixtures recorded: `contract/fixtures/v0/history-*.json`, `message-accepted-duplicate.json`, `idempotency-conflict.json`; the app tests read them. |

## Other checks

- **Android build and on-device SQLite.** `assembleDebug` succeeds. The APK was installed over the T-207 build on the S23+ (the device key survived), started with `am start` while the phone stayed locked, and did not crash: `radio.db` was created on the phone with the four tables (`bot`, `message`, `sync_state`). That exercises `AndroidSqlDatabase`'s schema creation and queries. It did **not** exercise saving data: the app could not reach `<bjslab tailnet address>:8643` from the idle, locked phone (the plugin itself answered from bjslab), so no bot list or message was written. The write path on Android's SQLite is covered by the JVM tests only until the morning proofs run.
- **Changes to the phone:** media volume set to 0 (already was), the debug APK replaced. No settings changed. The screen was put back to sleep after each ADB step.

## Rerunning

- Plugin: `cockpit resources run --profile local-small -- sh -c "plugin/test.sh && python3 plugin/proof/mutation-check.py"`
- App: `cd app && cockpit resources run --profile local-small -- ./gradlew --no-daemon --max-workers=1 cleanTestDebugUnitTest testDebugUnitTest` (run `assembleDebug` as a separate job: both together was OOM-killed once in the 2 GiB slot)
