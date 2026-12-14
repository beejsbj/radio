# T-241 (rest): hands-free edges

Items 1 and 3 of T-241 (item 2, the proof-script quoting, landed in PR #28). Every item is either
fixed with a test that went red first for the stated reason, or recorded below as not fixable here,
with the reason and a phone recipe. No device proof ran: **not run: no ADB (phone off Wi-Fi)**.

## Item 3 and Sonnet's delta-check findings

| Finding | Result | Test |
|---|---|---|
| Keyword confirm at exactly `KEYWORD_WAIT_MS` depended on which event the engine saw first (Sonnet 2) | fixed: `at - unconfirmedSince < KEYWORD_WAIT_MS`, so the 1 s boundary is the same whichever event comes first | `HandsFreeKeywordBoundaryTest` (red: the 3550 hit-first case confirmed) |
| Status chip said "Mic off" while Radio was asking, and `unanswered` never showed in hands-free | fixed: the engine reports `micOpen` (`active && gateOpen`); the hands-free status shows `unanswered` after asking and before talking; a new `SpeechStarted` with nothing playing clears it. `CallRuntime.refresh()` uses `engine.micOpen` | `HandsFreeStatusTimelineTest` (red: status stayed talking, `micOpen` false while asking) |
| Non-volatile `spotter` (Hydrogen) | fixed: `@Volatile`. Read by the microphone loop, written by `adopt()` and `close()`. **No test**: a missing `volatile` is not observable from a deterministic JVM test | none |
| Leak if `createSession` throws (`TurnModel.kt`, Hydrogen) | fixed: the `SessionOptions` are closed when `createSession` throws. **No test**: needs ONNX Runtime's native library, which the JVM unit tests do not load | none; reverse by deleting the `try`/`catch` |
| `loadHandsFree` leaked the turn model when the spotter threw an `Error` (e.g. `UnsatisfiedLinkError`) | fixed: extracted `loadHandsFreeModels`; an `Error` from the spotter closes the loaded turn model, then rethrows | `HandsFreeModelsLoadTest` (red with the `Throwable` catch removed: turn model closed 0 times, not 1) |
| Unhandled actions logged the whole action text, which includes message content (privacy rule: no transcript content in production logs) | fixed: `CallRuntime.unhandled(action)` names only the action's class | `UnhandledActionLogTest` (red: the message contained "move the dentist to thursday") |
| `summarise.py` printed an empty table when the spotter had hits but the log had no call header | fixed: prints `WARNING: N spotter hit(s) in the log, but no call with proof audio files/ header…` | `test_summarise.py` `MissingCallHeader` (3 tests; red: no warning) |

## Item 1: keyword spotting

### k04 loses "ten" — not fixable from the code; recipe recorded

The turn text for k04 is "tell rose the meeting moved to thursday at" (42 characters): the word is
missing from the recogniser's output, not dropped by the Kotlin that follows it. No unit test can pin
that, because the recogniser is native and needs the model. I am not guessing at a fix.

Recipe (`not run: no ADB (phone off Wi-Fi)`):
1. `app/proof/turn-latency` k04 run on the S23+, as `cockpit handbook s23+/capabilities` describes.
2. Repeat with (a) 1 s of trailing silence after the last word, and (b) a different final word
   ("…at five"). If (a) recovers "ten" the cause is the end-of-audio cut; if only the word matters
   it is the recogniser, and the ticket is a model question, not a call-engine one.

### The 15 s slowdown in one locked call — likely Samsung little-core placement; recipe recorded

Not a code defect that I can show. The reasoning: in a locked hands-free call nothing plays until the
reply, so the process stays in the `moderate` cpuset on the little cores (see
`docs/research/2026-12-13-locked-speech-speed.md`). T-231's primer covers replies only, not the
listening side. So the first turn after lock is the slow one.

Recipe (`not run: no ADB (phone off Wi-Fi)`): during a locked hands-free call, sample the process
cpuset as `app/proof/locked-speech-probe.sh` does, once with and once without a silent track playing.
If the cpuset moves to the big cores with the silent track, open a ticket for a listening-side primer.
I did not add one: it costs battery for the whole call, which is Burooj's call.

### The 600 ms cliff (Sonnet finding 1) — declined, with reason

`MIN_PHRASE_MS = 600` is a hard cutoff; I did not add a softer rule. A hit from the previous stretch
arrives at most `L − gap ≈ 650 − 300 = 350 ms` into the next one; a phrase hit in the current stretch
arrives at about 1050 ms or later. The cliff only bites when the spotter lags 900 ms or more. Check
the run 6 table on the phone (`not run: no ADB`); if lag ≥ 900 ms shows up there, reopen.

## Proof

- `:app:testDebugUnitTest :call:test :speech:test`: BUILD SUCCESSFUL.
- `assembleDebug` (its own run): BUILD SUCCESSFUL.
- `python3 -I app/proof/turn-latency/test_summarise.py`: 6 tests OK.
