# T-230: PR #5's review follow-ups

Every proof ran on this branch's final commit with `radio-mac-gradle`. Red means: the test failed for the stated reason with the fix removed (by hand, in the working tree), then the fix was restored.

| Criterion | Proof | Result |
|---|---|---|
| Two drops in a row after a backend restart don't fail a sent turn | `BotStreamFollowerTest` (a `FakeBackend` that restarts, then drops twice before any event). Without the cursor reset the reconnects report `restarted` as `[false, true, true, true]`; with it `[false, true, false, false]` | passed; red first |
| Ending a call while the pipeline is built closes it | `VoiceFrontLoadTest`: close then cancel the scope, and cancel alone, while a factory that can't be interrupted is still running. With `built?.close()` disabled both fail (never closed) | passed; red when the fix is disabled. The code already closed it (T-213, PR #12); nothing tested it. |
| Smaller edge: `_percent` not reset on a new fetch | `SpeechModelStoreTest.a new download starts its progress at 0...` | passed; red with the reset removed |
| Smaller edge: failed download leaves the phase on Preparing | `VoiceFrontPrepareTest.a download that fails is reported as the models failing...` and `CallStatusLineTest` | passed; the first is red when `onModelsFailed` is not called. The runtime's three-line `onModelsFailed` override has no test of its own (see below). |
| Smaller edge: download joined on mobile data skips the prompt | `SpeechModelStoreTest.a download started on Wi-Fi and joined from mobile data asks first` and the "agreed" and "nothing left" cases | passed; red with the old rule (a running download is no ask) |
| Smaller edge: first reply's end clears the second's focus | `VoiceFrontSpeakTest.a reply's end doesn't give up the next reply's audio focus` | passed; red without the ownership check |
| Smaller edge: Started after Stopped | `VoiceFrontSpeakTest.a reply stopped while its track is being made reports no start after the stop` | passed; red without the check under the playback lock |
| Smaller edge: `close()` racing `addOnModeChangedListener` | Fixed with a lock, **no test**: see below | not run |
| Whole change | `:app:testDebugUnitTest`, `:call:test`, `:speech:test`, then `assembleDebug` as its own run | all passed |

## Declined or not tested

- **The mode listener race has no test.** The window is two statements wide and the listener's presence can't be seen from outside (Robolectric's `AudioManager` shadow doesn't expose its listeners). The fix is a lock that both `adopt()` and `close()` take, so a listener is registered only if `close()` hadn't run, and removed by `close()` if it had been.
- **The runtime's `onModelsFailed` override** (it sets `CallPhase.VoiceFailed`) is not tested: `CallRuntime` needs a real `VoiceFront` and the native speech library. The screen's wording and the front's reporting are tested.
- **Not joined, on purpose.** The ticket suggests `speak()` should join the cancelled job. It doesn't: a native render that ignores cancel would then hold every later reply back. Instead each reply asks for focus under one lock (giving up the earlier request first) and gives up only its own request while it is still the one held.

## Round 2 (Opus's and Hydrogen's reviews of c4a7afb)

- **Blocking: a reply replaced before it asks for focus gave up the next reply's focus.** Its `finally` called `abandonFocus(null)`, which meant "everything held". Now `abandonOwnFocus(request)` (only that reply's request, only while it is the one held) and `abandonAllFocus()` (the call ends) are separate calls, and a reply that made no request abandons nothing. Test: `VoiceFrontSpeakTest.a reply replaced before it asks for focus doesn't give up the next reply's focus`, deterministic: u1 is held just before its focus request (`beforeFocus`), u2 replaces it and holds focus, u1 is let go. Red without the fix (u2's request was abandoned), green with it.
- **A track made late for a replaced reply** no longer overwrites (and then nulls) the current reply's `track`: the reply checks it is still current under `playbackLock` before touching the field, and frees the track it made when it isn't. Test: `a track made late for a replaced reply is released and doesn't replace the current one`: red without the fix (stopping u2 paused nothing), green with it.
- `BotStreamFollower`'s doc says what a second restart before any event does.
- A progress report arriving after the models failed no longer brings back "Getting voice ready" (one guard in `CallRuntime`; untested, as `CallRuntime` is).
- Not changed: `playbackLock` is held across `AudioTrack.play()` (a nit); `close()` still takes no lock around `closing` and the listener hand-over (Hydrogen's window, narrow). The mid-download change to mobile data is T-258.
