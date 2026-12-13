# T-228 proof: queued messages keep sending after Radio is closed

Each claim, the check that backs it, and what the check showed. Commit under test: the head of this PR.

| # | Claim | Check | Result |
|---|---|---|---|
| 1 | With Radio closed, a queued message is delivered, once, in order | `OutboxWorkerTest > with Radio closed, the worker delivers what was queued, in order` | passed |
| 2 | "Network available" is not "tailnet reachable": an unreachable backend is a retry, the message stays queued (never marked not sent), and goes out once when the route is back | `OutboxWorkerTest > a network that can't reach the backend is a retry, never a failed message` | passed |
| 3 | A refusal that can never succeed is still marked not sent (the worker doesn't retry it forever) | `OutboxWorkerTest > a message the backend will never accept is marked not sent, and the worker is done` | passed |
| 4 | The job is one unique work request, needs a network (`CONNECTED`), and backs off | `OutboxWorkerTest > it is asked to run once at a time, only with a network, and keeps trying with backoff` | passed |
| 5 | The in-app runner and the worker never send at once, and together send each message once | `OutboxLeaseTest > the in-app runner and the worker together send each message once, one at a time` | passed |
| 6 | A drain cancelled mid-send frees the lease and the message is resent under the same id | `OutboxLeaseTest > a drain that is cancelled mid-send leaves the lease free and the message queued` | passed (see "What the red run doesn't show") |
| 7 | Sending or retrying hands the queue to the worker, even if the view model is cleared right after | `RadioViewModelTest` (two tests) | passed |
| 8 | Stopping the app with something queued schedules a delivery; with nothing queued it doesn't | `OutboxLeaseTest > stopping the app schedules a delivery only when something is queued` | passed |
| 9 | On the phone, locked, Radio closed: the message is delivered by the worker and the plugin's history has it exactly once | `app/proof/background-send-proof.sh` | **see "Phone proof"** |

## Red, then green

- `unit-tests-red.txt`: the same tests against a tree with the feature stubbed out (`red-stubs.diff`: no lease, `scheduleIfPending` does nothing, the worker returns success without draining, the scheduler has no `CONNECTED` constraint, the view model never calls the scheduler). 8 of 74 app tests failed, each for the reason its claim states (two sends in flight instead of one; worker `Success` where `Retry` was expected; `NOT_REQUIRED` where `CONNECTED` was expected; scheduler count 0 where 1 was expected; the queue left undrained).
- `unit-tests-green.txt`: the same tests on this commit: 74 app tests, 0 failed. (`testDebugUnitTest`, Daytona `android` profile. The speech module's 3 tests also passed: 77 in all.)

### What the red run doesn't show

The stubs were applied all at once, not one at a time, so the red run shows the tests catch the feature's absence, not that each test catches its own piece alone. The test "a drain that is cancelled mid-send ..." passes in the red run too: without a lease a cancelled drain frees nothing and the resend still happens. It guards the lease against a future change that would hold it across cancellation, and it did not go red.

## Phone proof

**Not run: phone in use by Burooj.** The proof needs the phone locked and Radio closed. It was awake and unlocked from about 14:03Z onwards (Burooj is using it), so `app/proof/background-send-proof.sh` stopped by itself without touching the phone (`isKeyguardShowing=false`), and I stopped the watcher that was retrying it. Nothing was installed or sent.

To run it, when the phone is locked and Burooj is happy for the debug build to replace Radio on it (data is kept):

```sh
# 1. build the debug APK on bjslab (`cockpit resources run --profile local-small -- app/build.sh assembleDebug`): its debug key signed the installed Radio, and an APK signed with any other key (Daytona's, the Mac's) is refused by `adb install -r`
# 2. on bjslab, under the phone lock, with the APK path:
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/background-send-proof.sh /path/to/app-debug.apk
```

It force-stops Radio, queues "test from Radio's background sender, no reply needed" to Otto through the debug receiver, waits for the worker's `Delivered the queue` line, and asks the plugin's history route whether the message is there exactly once (exit 0 only when it is). It stops, changing nothing, if the phone is not locked, and holds media volume at 0.

The APK this branch builds (`assembleDebug`, Daytona) succeeded; its sha256 is `3f2344ceed7b0601bf62b280fdccb7e19068c9d81ef832726a390d2e1cdcfa27` (built from `86ba284`'s code; later commits on this branch only add proof files).
