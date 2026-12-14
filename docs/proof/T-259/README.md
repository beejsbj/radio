# T-259: small leftovers from PRs #27, #28 and #30

| # | Item | Result | Test, and why it was red |
|---|---|---|---|
| 1 | `VoiceFront`: `if (track === t) track = null` ran outside `playbackLock`; a replaced reply could clear the current reply's track | fixed: check and clear in one step under `playbackLock`, the lock the next reply stores its track under | **No test: covered by a review argument.** The window is between the check and the write; no deterministic JVM test can interleave a newer reply's store there. `VoiceFrontSpeakTest` still passes |
| 2 | Closing the turn model threw over the original `Error` | fixed: `closeAllFor(failure, ...)` closes each, attaches a failed close with `addSuppressed`; used in `loadHandsFreeModels` and in `load()`'s cleanup (where one failed close also stopped the rest from closing) | `HandsFreeModelsLoadTest` "an Error from the spotter is not hidden by a turn model that fails to close": the thrown exception was the close failure |
| 3 | A rethrown `Error` escaped `prepare()` and crashed the app | fixed: `prepare()` reports any `Throwable` as "Speech models failed to load"; `OutOfMemoryError` still propagates | `VoiceFrontPrepareTest` "a native library that is missing is reported as the models failing, not a crash": the `UnsatisfiedLinkError` escaped. "running out of memory is not swallowed into a report" guards the exception (it passed before and passes after) |
| 4 | A "send now" heard after the wait, with the turn still open, acted but its words stayed in the text | fixed: a trailing phrase whose wait ran out is remembered (`lapsed`) until a later stretch with speech ends; a late hit for it takes it off the text. A hit at the very end of the wait is expired first, as the tick would, so the two orders still give the same turn | `HandsFreeKeywordBoundaryTest` "a late send now ends the turn and its words don't go to the bot": sent "add eggs send now". The existing "hold on said on its own does not take hold on off the stretch before it" test went red on a first attempt that stripped without remembering which stretch the phrase was in, and is what the `lapsed` rule is for |
| 5 | `HandsFreeKeywordBoundaryTest` needed a 1001 ms case | added: "a hit a millisecond after the wait ends arrives after the tick that sent the turn" (it passes: the behaviour was right, the case was missing) | n/a |
| 6 | `TurnModel.kt` comment said the session frees the options | fixed: it says `close()` does, and the constructor if the session can't be made | comment only |
| 7 | `old-private-files.sh:3` said "7 of 9 checks" | fixed: "30 of 35" (counted: `LIB=… test-private-files.sh` prints 30 `FAIL`) | `app/proof/test-private-files.sh`: 35 of 35 pass |
| 8 | The "no answer" chip clears for any sound that starts speech detection | **left to T-216**, with a note there. It needs to know whose voice started the speech; there is no one-line fix | n/a |

## Proof (final commit)

- `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: BUILD SUCCESSFUL (app 471 tests, call 102, speech 12; 0 failures, 0 errors, 0 skipped).
- `assembleDebug` (its own run): BUILD SUCCESSFUL.
- `app/proof/test-private-files.sh`: all passed (35 of 35).
- Phone: not run (no ADB, phone off Wi-Fi); none needed.

## PR #34 round 2 (Opus review)

- `VoiceFront.prepare()` now lets every `VirtualMachineError` through (out of memory, stack overflow, internal error), not just `OutOfMemoryError`. Tests: `VoiceFrontPrepareTest` stack overflow / internal error propagate (red against 60daf24: both were reported as "failed to load").
- A late "send now" takes the phrase off the text only within `HandsFreeTurns.LATE_HIT_MS` (2 s) of the transcript; later, it still ends the turn but the words stay. Test: `HandsFreeKeywordBoundaryTest` (hit 2.75 s late; red against 60daf24: it stripped the words), plus a 1999 ms hit that still strips.
- `load()`'s `closeAllFor` path is covered: `VoiceFrontLoadTest` "a hands-free model failing after the pipeline is built closes the pipeline" (the spotter's native library fails to load on the JVM). Mutation: removing the `closeAllFor` call turns it red.
- Left alone, as the review said: `decide()` discards a tick in a rare case; harmless.
