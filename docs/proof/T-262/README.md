# T-262 proof: pausing the screen keeps the speech models loaded

All Gradle runs ran on the Mac lane (`radio-mac-gradle`), one at a time. `summary.txt` has the red and green results
and counts from every run (the raw logs were trimmed).

| Criterion | Proof | Result |
|---|---|---|
| Pause releases the microphone and doesn't unload the models (spoken trigger on) | `VoiceMessageRuntimeTest` (pausing…; a recording in progress…; pausing while the models load…) and `VoiceMessagePauseTest` (the screen's real lifecycle) | red on a no-op `paused()` (4 of 15), then green |
| Resume reopens the microphone without reloading the models (one model load across pause and resume) | `VoiceMessageRuntimeTest` (made 1, prepares 1, opens 2) and `VoiceMessagePauseTest` (one recogniser) | green; the runtime test passes on the stub too, because it only goes wrong once pause is wired, so the UI test is the one that was red for it |
| Stop or leave unloads the models and the microphone as before; the existing `closed()` tests pass unchanged | `VoiceMessageRuntimeTest` (stop after pause frees the recogniser, and the next visit makes a new one) plus every pre-existing `closed()` test, untouched | green |
| Human, S23+: pull the notification shade and back with no multi-second "loading" gap | not run: needs Burooj | recipe: spoken trigger on, open a conversation, wait until it listens, pull the shade down for 2 s, close it, say "Hey <bot>, message: …" at once; it should work with no "loading" wait |

## Round 2 (review of PR #47)

| Finding | Change | Proof (red first, then green) |
|---|---|---|
| Haiku 1: nothing broke when the explicit `mic?.close()` on pause was removed | a test where the microphone finishes opening after the recorder had stopped listening: only the runtime's own close switches it off | `pausing turns the microphone off even when the recorder believes it is already off` |
| Haiku 2: the models stay loaded with no cap | stated in the code and the PR: they stay while the screen is paused, until it stops. `ComponentCallbacks2.onTrimMemory(RUNNING_LOW or higher)` also frees them while paused (a screen in front keeps them) | runtime test and `VoiceMessagePauseTest` (trim while paused frees, the next visit loads afresh; trim in front keeps) |
| Haiku 3: half a word could join the next recording | closing the microphone drops the recogniser's turn in flight (`cancelCurrentTurn`) once the microphone has stopped feeding it; a call's gate close is unchanged | `VoiceFrontPauseTest` (3 tests; the call-gate one is a guard that was green throughout) |
| Haiku 4: a quick pause and resume may say "microphone in use" | left, as asked: needs the phone | not run: needs Burooj (see below) |
| Haiku 5: the flake attribution | corrected below | |

Not run: rapid toggles on the S23+. Recipe: spoken trigger on, pull the shade down and close it five times in a
second or two, and speak the trigger after the last one; the trigger should work, and a "microphone in use" notice, if
it shows, is the glitch Haiku described (the microphone does not stay on). Also: pause mid-word, resume, say a different
word; only the new word should be heard.

## A flake that is not this change

A single full `:app:testDebugUnitTest` run sometimes fails one test with `UncaughtExceptionsBeforeTest` ("uncaught
exceptions before the test started"): an exception from an earlier test reaches the next `runTest` in the same JVM.
Which test fails varies from run to run, and a full run sometimes passes. `origin/main` shows the same failure
(`summary.txt`). The logs do not name the source; the one report I read listed `CallServiceTest`'s deliberate
fatal-error test as the suppressed cause, which is a lead, not a proof. It is ticket T-270. The lane here runs the
`calling` package on its own, and I left `CallServiceTest` alone: #37 and #42 are changing that area.

## Accepted: half a word from before a pause on a very fast resume (T-281 item 3)

Closing the microphone for a pause drops the recogniser's turn in flight once the old microphone has stopped feeding
it. If the screen is back and the gate open before then, the drop is skipped, because the recogniser is already hearing
the new turn and a drop would take that with it (T-281 made the check and the drop one step under the pipeline's write
lock, so a drop that does run can no longer take the new turn's first audio). In that case a half-word spoken just
before the pause can join the next recording.

Accepted, not fixed:
- the window is the old microphone's stop: one read of 512 samples, about 32 ms, and never more than
  `MIC_STOP_TIMEOUT_MS` (1 s);
- what can join is Burooj's own speech, on his own phone, and it shows in the recorder's live words before anything is
  sent;
- a fix would make opening the gate wait for the old microphone to stop, a wait on every resume to remove a rare
  fragment.

Not checked on the phone: what `cancelCurrentTurn()` in the speech-core library drops (T-281 left it out of scope).
