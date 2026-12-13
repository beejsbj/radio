# T-238 proof: the review findings on the background outbox (PR #7, F1–F8)

Each fix is test-first: `unit-tests-red.txt` is the same tests against a copy of the tree with the old behaviour put back (`red-stubs.diff`): 6 of 80 app tests failed, each for the reason named. `unit-tests-green.txt`: 83 tests (80 app + 3 speech), 0 failed, at the final commit.

| Finding | What was done | Proof |
|---|---|---|
| F1 not expedited, so Doze defers a notification reply | the request is expedited (`RUN_AS_NON_EXPEDITED_WORK_REQUEST` when quota runs out) | `the worker is expedited…` (red: not expedited) |
| F2 a new send queues behind a stale backoff | `REPLACE`: every send starts a fresh pass. Safe because a cancelled pass lets go of the lease and its message is resent under the same id, which the backend de-dupes. The choice is written in `WorkManagerOutboxScheduler`'s comment | `a new send replaces the waiting pass…` (red: it was a blocked child) |
| F3 a send cancelled between store and schedule is never scheduled | queue-and-schedule run under `NonCancellable`; `onStop`'s check runs in a process-wide scope (`RadioGraph.scope`), not the activity's | `RadioViewModelCancelTest`: steps the dispatchers so the cancellation lands between the commit and the schedule (red: stored, not scheduled). `onStop`'s scope is **not** tested: `shortcut: MainActivity.onStop wiring untested; it is one line, and a test needs a full activity` |
| F4 the scheduling test didn't test its name | replaced with two tests that read the request's shape (expedited, `CONNECTED`, linear 20 s backoff) and the chain shape (one pass, enqueued, not blocked) | the tests above |
| F5 phone-proof recipe | `background-send-proof.sh`: stops if `adb install` fails (and says to build on bjslab, whose debug key signed Radio); `--include-stopped-packages` on the broadcast; on timeout prints `dumpsys jobscheduler` for Radio so a deferral can be told from a failure; `docs/proof/T-228/README.md` no longer offers Daytona for the APK | `bash -n` only: the script touches the phone, and **not run: no ADB (phone off Wi-Fi)** |
| F6 a revoked key is retried forever | `Unauthorized` and `NoKey` are no longer retryable: the message is marked not sent with "The backend no longer accepts this phone's key. It may have been revoked: ask for a new one." and the conversation shows it ("not sent: … · tap to try again"). Tapping again sends the same message once the key is sorted out | `a key the backend refuses stops the retries…`, `a phone with no key yet…` (red: retried), `ConversationScreenTest` (the words on screen). Not done: a notification for it; `shortcut: shown in the conversation only; a notification when Radio is closed can follow T-221's channel if wanted` |
| F7 `RadioViewModel`'s default outbox makes a second lease | the parameter is required | compiles; tests pass `Outbox(store, backend)` |
| F8 a throwing pass ends the chain | the worker catches an exception and asks to be run again | `a pass that throws asks to be run again…` (red: it threw) |

The phone proof (`app/proof/background-send-proof.sh`) was **not run: no ADB (phone off Wi-Fi)**. Nothing was installed on the phone and the gateway was not touched.

Side effect worth knowing: a 401 elsewhere (the in-app event stream, a call) already showed "The backend refused Radio's key"; its wording is now the plainer one above too.
