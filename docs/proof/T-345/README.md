# T-345: T-218 follow-ups, proof

The follow-ups from #35's reviews: items 1, 2, 4, 6, 7, 8 and 9. Items 3 (a spoken "no" while locked) and 5 (fillers
beyond "okay") are Burooj's calls and are left as they are.

Everything here is a unit test or a timeline through the real call engine, on the Mac lane. No phone was used, and no
device proof was run.

## Each item, its test, and its switch-off

Each test was red before its fix. Each switch-off removed the fix or the line again, and the test went red.

| Item | What changed | Test | Switch-off |
|---|---|---|---|
| 1. The lock check at answer time | `CardAnswers` takes the answer path out of `CallRuntime`, so it can be tested | `CardAnswersTest` "a yes while the phone is locked is not sent…" | Removing the check made it red |
| 2. A dark screen is said up front | `CallEvent.PhoneLocked`, posted on a change by the runtime's `LockChanges` on the 1 s ticker. A card read while locked or dark says "…Approve it on the phone." (or "Answer it on the phone.") and asks nothing | `SpokenApprovalsFollowUpsTimelineTest` "with the screen dark as the card is read…" and "once the screen is on again…"; `CardAnswersTest` "the engine is told of a lock change once…" | Three separate removals all made it red: the check in `SpokenApprovals.quiet` (redone with stderr captured; the first run was inconclusive), the engine ignoring the event, and `LockChanges` |
| 4. A ducked reading counts as heard | A card's reading is stopped when another app takes the audio with ducking allowed (`Speak.cutIfDucked`). A reply ducks and plays on | `VoiceFrontPrimerTest` "a card's reading ducked under another app is stopped…" and "a reply ducked under another app plays on" | Removing the CAN_DUCK branch made it red |
| 4. Its bound | A cut reading is read again only after `REREAD_PAUSE_MS` = 4 s, and at most `MAX_REASKS` = 2 times. Then the call says "I'll leave that one on the phone." | "a reading cut short is read again only after a pause"; "a reading cut every time is left on the phone after its re-asks" | Setting the pause to 0 made it red |
| 6. Text | The `Feel.kt` help text says a screen going dark mid-call stops voice answers. The KDoc order in `CallRuntime` is fixed | The diff | — |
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

## How to run

```sh
~/.local/bin/radio-mac-gradle <worktree> :call:test :app:testDebugUnitTest
```
