# T-247: updater follow-ups (Opus's delta check of PR #16, at 6addce7)

## What changed

1. **Call hold re-checked before the commit.** `ApkInstaller.install` takes `mayCommit`, asked right before `session.commit()`. If a call started while the file was copied, the session is abandoned and the installer returns `UpdateFailure.CallStarted`; the updater goes back to `WaitingForCall` and installs when the call ends.
2. **A call that is still looking up its voice counts.** `Calls.active` (the call, or a start looking up its voice) feeds the updater's hold in place of `Calls.current`. `CallService` marks a start as starting for as long as `starting` is set, and clears it on every way out (begin, stop, destroy).
3. **Cancel while downloading.** The Downloading banner has a "Cancel update" button (`UpdateBannerTest`; `Updater.cancel` while downloading was already tested: it cuts the connection and ends at Idle).
4. **A stale job can't change the state.** Each start and each Cancel moves a generation on; `run()` writes the state only while its generation is current. After the hold, `run()` also checks it is still active before it starts the install.

## Criteria

- **1, 2, 4: unit tests, red on 6addce7's code (stubs only for compiling), green after.**
  - 1: `UpdaterTest` "a call that starts while the file is being copied holds the install, and nothing is committed". Red: the fake committed during the call (installed 1, state Updated).
  - 2: `CallServiceTest` "a call that is still looking up its voice already counts as a call for the update hold". Red: `Calls.active` was false during the lookup.
  - 4: `UpdaterTest` "a refusal that arrives after Cancel does not bring a failure back onto the screen". Red: state was Failed, not Idle.
- **3:** `UpdateBannerTest` "while the update downloads the banner can cancel it". Red: no such button.
- **5 (installing in the background after a call ends): `not run: no ADB (phone off Wi-Fi)`.** Recipe: start an update while a call runs, leave Radio (home), end the call from the notification, watch `adb logcat -s CockpitRadioUpdate` and the banner when Radio is opened again: it should be Updated, or a plain failure message.

## Not done / not checked

- `SessionApkInstaller`'s own `mayCommit` check isn't unit-tested (it needs a real `PackageInstaller`); the updater's reaction to `CallStarted` is. shortcut: cover it on the phone run, or with Robolectric's package-installer shadow when one is worth the setup.
- A test that Cancel *at the same instant* a call ends is safe was tried and passes on the old code in a single-threaded run, so it proves nothing and was dropped; the generation check and the `ensureActive` guard are there for the threaded case.
- `ConversationReviewTest` ("a reply that grows doesn't pull Burooj back down...") failed once in a full run under load and passed alone and in the next full run: a flaky Compose scroll test, not touched here.

## Proof (final commit)

- `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: app 559, call 142, speech 15; 0 failures; merged with main at c8cf689. `assembleDebug` (own run): BUILD SUCCESSFUL.

## Round 2 (Opus's review 6324681907)

All Gradle runs on the Mac lane (`radio-mac-gradle`); none on bjslab or Daytona.

- **Fix 1 (item 4's test could not fail).** New test `UpdaterTest` "a refusal that comes back after Cancel, with no suspension after it, stays off the screen" (Opus's probe): Cancel lands inside `install()` and the refusal returns with nothing to suspend on. Red with `show()`'s generation check removed (a scratch clone): that test fails at `UpdaterTest.kt:563`; the other 30 `UpdaterTest` tests pass, including the old item-4 test, which is why the old test proved nothing. Green with the check.
- **Fix 2 (a test passed only by order).** `CallServiceTest` now resets `Calls` before and after each test. Shown with a throwaway pair of classes (scratch clone only, not committed) that force the order with `@FixMethodOrder(NAME_ASCENDING)` so a test that leaves the start flag set (as the Error test does) runs first, then the new test's first assertion: without the reset it fails ("no call before the start", `OrderRedTest.kt:35`); with the reset it passes (`OrderGreenTest`).
- **Fix 3 (check, then write, without a lock).** `Updater.show()`'s check-and-write and `cancel()`'s generation move and Idle share one lock. No test: the window is a few instructions across threads and cannot be hit on demand; the code is the proof, and the existing Cancel tests still pass.
- **Fix 4 (nits).** The T-247 test no longer sits under #32's comment; `callActive`'s doc says "running or starting".
- **Left alone (Opus 3, 7).** A call that starts between the last check and the end of Android's install is still ended: narrowed, not closed, and it predates this PR (to be filed as a follow-up). Item 5, the background install after a call, is still `not run: no ADB`.
- **Counts (merged with main at 9fd40d9):** app 560, call 142, speech 15; 0 failures, 0 skipped. `assembleDebug` (own run): BUILD SUCCESSFUL.
