# T-210: proof for the PR #4 fixes, round 2

Fixes for Gemini's re-review (the duplicate-send race) and Opus's re-review at `0396238` (the same race, the empty ADR 0004, and four smaller findings). Final head: see the PR comment; this folder is committed on it, so the code under test is the commit before the one that adds these files.

Where it ran: the tree is the PR branch with `main` (T-211, #5) merged in, rsynced to `/mnt/server-ssd/BJsWorkspace/scratch/cockpit-radio-t210-fix2/` on bjslab. Plugin jobs ran through `cockpit resources run --profile local-small` (Hermes Agent's venv). The bjslab slot was held by other jobs for most of an hour, so the Gradle jobs ran on Daytona (`daytona-run --profile android`), which CLAUDE.md allows for Gradle work. The sandbox can't reach `services.gradle.org`, so each Gradle job first points the sandbox copy's `gradle-wrapper.properties` at Gradle's GitHub release for the same version (checksum unchanged). The repo's wrapper file is not changed.

| Proof | Result | Evidence |
|---|---|---|
| Duplicate-send race tests, red before the fix | **Red for the stated reason** on `server.py` at `0396238`: 5 copies reached the bridge, a different text got 202 instead of 409, 6 attempts instead of 2 | `plugin-red.txt` |
| Plugin tests with Hermes Agent, final tree | **Passed**: 58 passed, none skipped | `plugin-final-run-and-mutations.txt` |
| Plugin mutation check (16 breaks) | **Passed**: each break turned its named tests red; baseline and restored 58 passed | same file |
| App unit tests (`testDebugUnitTest`, all modules) | **Passed**: 68 tests, 0 failures (65 in `:app`, 3 in `:speech`) | `app-unit-tests.txt` |
| `assembleDebug`, a separate job | **Passed**: BUILD SUCCESSFUL, `app-debug.apk` 74.7 MB | `assemble-debug.txt` |
| App switch-off check (15 breaks) | **Passed**: each break turned its named tests red; baseline and restored 65 tests, all passed | `app-switch-off.txt` |
| S23+ proofs 1b and 2b | **Not run**: the phone is locked and needs Burooj | `../phone-recipe.md` |

Notes:

- The log rule "a later complete copy replaces an earlier one" has no separate pre-fix red run. Its proof is the mutation that puts the old rule back, which turns `test_a_later_complete_copy_replaces_an_earlier_one_as_it_does_on_the_phone` red.
- The `record()` vs `close()` fix is proven the same way (mutation), because the race itself can't be made to happen on demand; the test shuts the worker down without the closed flag, which is the state the race leaves.
- The first merged run failed 11 tests because the test file's scripted bridge didn't take `kind` (T-211's new argument). That was the test fake, fixed in the commit after; the merge also left two `val context` declarations in `MainActivity.kt`, which broke compilation until fixed.
- Opus's two probe tests (two copies at once; waiters on a failed first copy) are covered by `test_copies_arriving_together_while_the_log_is_read_reach_the_bot_once` (5 copies) and `test_many_waiters_woken_by_a_failed_first_copy_retry_exactly_once` (5 waiters), with the log read made slow so the window is real.
