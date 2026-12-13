# T-235: the second review pass (after #9 landed): red first, then green

Reviewers: Hydrogen (H2, H3, H4) and Opus (six non-blocking items) on `7e439e5`. `origin/main` `cd1aed6` (T-221, ntfy) was merged in
first (`745d6ed`, no rebase). Each fix has a test that failed before it.

| Finding | Fix | Test (red first) |
|---|---|---|
| H2: Try again with nothing published says "up to date" | `retry()` returns `UpToDate(…, nothingPublished = true)` for a null `latest` | `UpdaterTest › Try again when nothing is published any more…` |
| H3: `cancel()` deletes the cache on the caller's thread | `cancel()` only cancels the job; `run()`'s `finally` deletes on `io` | `UpdaterTest › cancelling leaves deleting the download to the io dispatcher, not the caller` |
| H4 / Opus 2: an APK that fails `apksigner verify` exits with no message | the exit status is checked on its own and a plain reason printed | `test_publish_script_refuses_when_apksigner_says_the_signature_does_not_verify` |
| Opus 1: cancelling doesn't stop a download in progress | a watcher coroutine cuts the connection when the download is cancelled; the loop checks `ensureActive()`; the comment now says what is true | `UpdateSourceTest › cancelling stops a transfer at once, though the server keeps sending` (a throttled 600 kB body; red = the cancel waits out the transfer) and `UpdaterTest › cancelling a download stops it…` (passed before: `Updater.cancel()` already ended at Idle) |
| Opus 3: a partial download left by a killed Radio stays | `noteEarlierInstall()` empties `cache/updates` first, whether or not an install was pending | `UpdaterTest › a partial download left by a killed Radio is swept…` |
| Opus 4: the checksum comparison before Android's install step is untested | the comparison is `checksumFailure(expected, actual)`, tested (this one was written as a pin on existing behaviour, so its red is only that the function didn't exist: the stub returned null) | `InstallFailureTest › what is copied into the install session must have the published checksum` |
| Opus 5: nothing stops an update during a call | the install waits for the call to end (`UpdateState.WaitingForCall`, the banner says so and can cancel); the download goes ahead meanwhile | three `UpdaterTest` cases (call running at install, call starting during the download, cancel while waiting) and `UpdateBannerTest › while a call runs…` |
| Opus 6: unused import in `MainActivity.kt` | after the merge `lifecycleScope` is used (by #9's push setup), and a scan of the imports of every changed Kotlin file finds none unused (it found two in `HermesBackend.kt` that this pass made unused, now removed) | none: compile-level |

## Red

`radio-mac-gradle … :app:testDebugUnitTest` with the tests added and the new API stubbed (same method as before): **256 tests, 9 failed**:

```
UpdateBannerTest > while a call runs the banner says the update waits for it, and can cancel FAILED
InstallFailureTest > what is copied into the install session must have the published checksum FAILED
UpdateSourceTest > cancelling stops a transfer at once, though the server keeps sending FAILED
UpdaterTest > cancelling while it waits for a call drops the update and installs nothing later FAILED
UpdaterTest > a call that starts during the download holds the install too FAILED
UpdaterTest > cancelling leaves deleting the download to the io dispatcher, not the caller FAILED
UpdaterTest > an update waits for a running call and installs when it ends FAILED
UpdaterTest > Try again when nothing is published any more says that, not that Radio is up to date FAILED
UpdaterTest > a partial download left by a killed Radio is swept when the updater starts FAILED
256 tests completed, 9 failed
```

and the plugin test failed (`test_publish_script_refuses_when_apksigner_says_the_signature_does_not_verify`).

## Green, on the commit that carries this note's code (`745d6ed` + the fixes)

| | tests | failed |
|---|---|---|
| app | 256 | 0 |
| call | 14 | 0 |
| speech | 12 | 0 |
| plugin (Mac) | 131 passed, 1 skipped | 0 |
| `app/test-git-version.sh` | all pass | |

`assembleDebug`: `versionCode='13' versionName='0.1.13+745d6ed'`; `apksigner verify --print-certs` digest
`8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca`. The plugin tests on bjslab are recorded in the PR.

## Conflicts in the merge of main (`745d6ed`)

Both sides kept in each: `AndroidManifest.xml` (#9's `RadioPushService` and `ReplyReceiver`, then `InstallResultReceiver`);
`MainActivity.kt` (imports from both; `BotListScreen` gets `updateState/updates` and `showSetupHint/onSetup`);
`HermesBackend.kt` (`registerPush/unregisterPush/face`, then `latestBuild/downloadApk`); `BotListScreen.kt` (the
Notifications button and the update ⋮ menu share the app bar, the banner sits above the list); `docs/contract/v0.md`
(`face` and push sections, then `app/latest`); plugin `adapter.py`/`server.py` (#9's push registry, notifier and `/face`
route, then `app_dir` and the `/app` routes, in one `create_app(...)` call).
