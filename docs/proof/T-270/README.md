# T-270: a deliberate fatal error no longer fails the next test

## Cause

`CallServiceTest` "an Error from a start's voice lookup is not swallowed" throws an `Error` on purpose, and it must escape (T-244). kotlinx-coroutines-test keeps a global collector of every exception no coroutine handled, once any test in the JVM has used a `TestScope`. The `Error` goes to it as well as to the thread's handler, and the next `runTest` in the same JVM (any `TestScope`, or a Compose rule, which uses one) fails with `UncaughtExceptionsBeforeTest`. Which test fails depends on which runs next in a full run, so it looked random. `ConversationReviewTest` "a reply that grows doesn't pull Burooj back down..." (T-264) failed once in a full run with the same exception, so it was very likely this.

## Fix

The test takes the `Error` out of the collector itself with one `runTest {}` and asserts the collector held it. A second test, `then a test that runs right after it starts clean`, sorts straight after it (the class is `@FixMethodOrder(NAME_ASCENDING)`) and runs a `runTest {}`; it is the check that nothing was left.

## Proof

- **Red before the fix:** with the drain missing, `then a test that runs right after it starts clean` failed with `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest` (the fatal test first runs a `runTest {}` itself so the collector is on, as it is in a full run).
- **The fatal-error test still proves the error escapes:** making the service's start job catch `Throwable` instead of `Exception` turned it red; restored after.
- **Five full `:app:testDebugUnitTest` runs in a row on the Mac lane**, on the pre-port head: 612 tests, 0 failures each. At the ported head: app 649, call 161, speech 17, 0 failures; `CallServiceTest` 12 tests.
