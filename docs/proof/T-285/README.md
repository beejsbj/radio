# T-285: `CallServiceCallAudioTest` "a start that fails gives the audio back" no longer races its own mode check

## Cause

A race in the test, not a leak in the product, and not T-270.

- Every CI failure (runs 49358291550, 49359421239, 49359621061) is `a starting call is already in communication mode expected:<3> but was:<0>` at `CallServiceCallAudioTest.kt:64`, inside the `starting()` helper. It is not the end-of-test assertions, and the class has no `runTest`, so T-270's `UncaughtExceptionsBeforeTest` cannot reach it. #13 does not touch this class.
- This test made the voice lookup throw at once. The start job hops to `Dispatchers.IO` twice (the own-voice print, then the lookup) and then catches the exception and calls `stopNow()`, which gives the audio back. When both hops finish before `startCommand` returns (a slow, loaded runner), the audio is already back in normal mode when `starting()` checks that a starting call is in communication mode. The service did exactly what the test asserts a line later; the test asked too early.
- Why only this test: every other test in the class keeps the lookup waiting on `lookup`, so nothing finishes before the check.
- Product: audio focus did **not** leak. The service gave it back; only the check was racing.

## Fix (test side, one change)

The test no longer throws from the lookup at once. It starts the call with the lookup waiting on `lookup` (as the other tests do), lets `starting()` check the mode, and then fails the lookup with `lookup.completeExceptionally(...)`. The rest of the test is unchanged.

## Proof

Red before, green after, counted when `startCommand` returns ("early" = the audio was already back, the exact line-64 failure). Counts are in `red-before-probe-counts.txt` and `green-after-probe-counts.txt`; the probe is `StartRaceProbe.kt.txt` (a throwaway, kept as text so it doesn't run in the suite).

| | Mac, 8 busy threads | Mac, 24 busy threads | Mac, idle | CI (4 cores) |
|---|---|---|---|---|
| immediate throw (before) | 10 / 300 early | 8 / 300 early | 0 / 300 | 7 / 200 early |
| gated, fails after the check (after) | 0 / 300 | 0 / 300 | 0 / 300 | 0 / 200 |

- The CI numbers come from a throwaway diagnostic PR (closed), run 49363124946. It also counted a third outcome, "never started" (a leftover `Calls` state making `start()` return early): 0 in both rows, so leftover state is ruled out.
- On an idle Mac the race does not show (0 / 300), which is why the test passed there 6 of 6.
- The rate in the probe (about 3 to 4 percent) is lower than the 3 failures in about 7 full CI runs. The test runs early in a fresh JVM, where the IO threads are cold and CI runs overlap; the probe runs warm. This difference is unmeasured, so treat it as a likely reason, not a finding.
- After the fix, the CI result of this PR and its re-runs is in the PR description.

## Seam

No separate regression test is needed or possible: the race is in how this test starts the call, and the gated start is the regression guard. If another test ever makes the lookup throw before the first check, the probe shows how to see it.
