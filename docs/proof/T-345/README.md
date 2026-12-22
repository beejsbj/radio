# T-345: T-218 follow-ups, proof

#46 covered items 1, 2, 4, 6, 7, 8 and 9. #58 (`b8f64dca`) added runtime coverage.
#61 (`a6d0c3f7`) changed item 3 with Burooj's agreement. A call started unlocked can deny an approval
by voice after the screen goes dark. A call started locked still answers no card by voice.
Item 5 is Burooj's decision. "Oh yeah" and "um yes" still count as yes. A filler before "okay" is unclear.

## Original #46 checks on the Mac lane

These are the checks and switch-offs as run before #61. They used no phone.

Each test was red before its fix. Each switch-off removed the fix or the line again, and the test went red.

| Item | What changed | Test | Switch-off |
|---|---|---|---|
| 1. The lock check at answer time | `CardAnswers` takes the answer path out of `CallRuntime`, so it can be tested | `CardAnswersTest` "a yes while the phone is locked is not sent…" | Removing the check made it red |
| 2. A dark screen is said up front | At #46, `LockChanges` sent `CallEvent.PhoneLocked` on a change at the one-second tick. A locked reading directed the caller to the phone and asked nothing. | `SpokenApprovalsFollowUpsTimelineTest` "with the screen dark as the card is read…" and "once the screen is on again…"; `CardAnswersTest` "the engine is told of a lock change once…" | Three separate removals all made it red: the check in `SpokenApprovals.quiet` (redone with stderr captured; the first run was inconclusive), the engine ignoring the event, and `LockChanges` |
| 4. A ducked reading counts as unheard | A card's reading is stopped when another app takes the audio with ducking allowed (`Speak.cutIfDucked`). A reply ducks and plays on | `VoiceFrontPrimerTest` "a card's reading ducked under another app is stopped…" and "a reply ducked under another app plays on" | Removing the CAN_DUCK branch made it red |
| 4. Its bound | A cut reading is read again only after `REREAD_PAUSE_MS` = 4 s, and at most `MAX_REASKS` = 2 times. Then the call says "I'll leave that one on the phone." | "a reading cut short is read again only after a pause"; "a reading cut every time is left on the phone after its re-asks" | Setting the pause to 0 made it red |
| 6. Text | At #46 the help said a dark screen stopped all spoken answers. #61 added the exception above. The KDoc order in `CallRuntime` was fixed | The diff | — |
| 7. A turn after a cut reading | A turn begun after a reading was cut, and before it is read again, goes to the bot. A clear yes or no, or a named choice, goes to neither and waits for the reading | "a turn begun after a reading was cut…reaches the bot"; "a yes begun after a reading was cut answers nothing…" | Removing the cut-turn check made it red |
| 8. Numbered choices | Two different numbers named means no choice, and the card is asked again | `SpokenApprovalsWordsTest` "two choices named by number name none…" | "First number wins" made it red |
| 9a. `startedLocked` reaches the engine | The start event is built by `CallRuntime.callStarted`, which has no default for `startedLocked`, so leaving it out of the call site doesn't compile | `SpokenAnswersTest` "a call the runtime starts on an unlocked phone asks the approval…" | Dropping the argument inside `callStarted` made it red |
| 9b. `cards.tick` in the engine's `Tick` | — (tests only) | "when the judge is slow, the phone's own rule answers the card on the call's tick" | Removing `cards.tick` made it red |
| 9c. The `startedLocked` guard in `decided()` | — (tests only) | `SpokenApprovalsUnitTest` "no answer is sent from a call started locked…" | Removing the guard made it red |

## The safer bound for item 4

A car's navigation can duck the call again and again. The orchestrator asked: if a ducked reading counts as unheard,
could a card be read forever? It can't. Every cut reading counts against the same `MAX_REASKS` = 2 as a reading said
over. So a card is read at most three times: the first reading and two re-reads, each re-read at least 4 s after the
cut. After that the call says "I'll leave that one on the phone." and moves on.

## Current checks

#89 added a lock check at a scheduled wake and another before the first audio frame.
If Radio detects a lock before playback, it can replace the invitation. A lock detected during
playback can rule out approval even if the caller heard “Yes or no?” and has since unlocked.
These checks came after the #46 switch-offs above.

Use these Gradle task arguments in a managed job. The timeline and runtime check the spoken refusal
after unlocking. The Feel page explains who can start a call and the cost of a denial.

```sh
:call:test --tests '*SpokenApprovalsFollowUpsTimelineTest' --tests '*SpokenApprovalsTimelineTest'
:app:testDebugUnitTest --tests '*CallRuntimeWiringTest' --tests '*CardAnswersTest' --tests '*FeelWakeTest'
```

## Device recipe for #61

This is a procedure. Record the exact revision and any unobserved transitions with each run.

This checks Android's lock state and the resulting card actions. It requires an isolated debug harness.
It does not establish microphone recognition, who spoke, or whether the caller heard the reading.

1. Reserve one idle test phone under the device lock. Use the device panel for operator actions. Use a
   fresh disposable package, with no network, microphone, pairing, enrollment or live bot. Leave every
   existing install alone. If these conditions or a safe way to lock and unlock the phone are missing, stop.
2. Mirror `CallRuntimeHarness` with one Direct call, `FallbackJudge(null)`, a scripted `CallVoice` and
   `FakeBackend` with one synthetic Otto and `stayOpen = true`. Use the actual `CallService.phoneLocked`
   at start and the runtime's normal lock checks. Use an in-process fake only. `dryRun` suppresses card
   answers and would invalidate this check. Keep cues and output silent and use no capture source.
3. Start a fresh call and card per case. After the stream opens and two lock checks agree, publish
   `approvalRequested("otto", "a1", "check the sample list")` or
   `questionAsked("otto", "q1", "Show the sample?", listOf("Yes", "No"))` on the fake.
   Deliver playback started and finished in order. Inject the scripted turn through the runtime listener
   as in `CallRuntimeHarness.says`, starting after playback finishes unless the row says otherwise.
   For an unlock, wait for two more checks before answering. Repeat lock cases with a dark screen and
   with the visible keyguard. If the state isn't observed, mark the case inconclusive.

| Start and change | Script | Expected observation |
|---|---|---|
| Unlocked throughout | Approval, yes | "Yes or no?" and exactly one `once` on a1 |
| Locked start, then unlock | Approval, no | Phone only, zero card answers |
| Unlocked, then lock before the reading | Approval, no | Invites only no, one `deny` on a1 and "Denied." |
| Same, one fresh case per word | Approval, stop / cancel / don't | Each can deny and close a1. Zero work stops |
| Same, with a cut during playback | Stop during the reading | No card answer from the cut |
| Same, stay locked or unlock after the reading | Approval, yes | "I didn't approve it. The screen was off or locked. It's on the phone." Zero answers and zero bot turns |
| Same lock before reading | Question, No | "Answer it on the phone." Zero card answers |
| Unlocked, then lock after a full reading | Approval, yes | Refusal at answer time, zero card answers |

Count ordinary bot turns separately. On a call started locked, or after a phone-only question,
a spoken “no” can reach the bot as a message without answering the card. An approval that invites
only a denial is different. Radio handles a “yes” to that invitation locally.

A denial closes the card. It cannot be approved again from that card. Check the fake's `answers`,
`voiceTurns` and `turnStops` and the scripted playback, including the unlocked positive control.
On success, timeout or failure, end the call and confirm the service and notification have gone.
Remove only the owned disposable install. Keep only per-case outcomes and counts, never a device ID,
recording, screen capture or private log.
