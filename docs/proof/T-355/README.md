# T-355: follow-ups from #42 (T-217 barge-in)

Synthetic timelines only: no phone, no real voice, nothing billed.

## Red first

`red-before.txt`: the 9 new tests against main at `3ded5a68`, the whole `:call` suite. 8 failed on their own assertions; the 9th (item 11) passes, as intended, because it pins behaviour that already held. Item 3's red shows CodeRabbit's case exactly: "mm-hm" said over the next reply was sent, and "what about Friday" was lost.

## The first green run failed, and why

`fcb82ec3` is its fix. The stop's words were kept, but sending them as a turn reset the turn rules (`HandsFreeTurns.finish`), which cleared the ignore of a stretch still under way over the next reply, so its "mm-hm" became a turn too. That ignore belongs to the stretch, not the turn. Mutation M3b pins it.

## Items, tests and mutations

| Item | Change | Test | Mutation |
| --- | --- | --- | --- |
| 1 | A second stop phrase is part of the stop only where it ends the stretch or a clause: "wait, stop the timer" sends "stop the timer"; "wait, stop" sends nothing | `InterruptionRulesTest`: `a second stop verb that starts his request keeps it` | M1 |
| 2 | A stop's words are admitted apart from a newer stretch (`HandsFreeTurns.admit`): it keeps its start, speaking state and spotted command, and the turn waits for its end | `BargeInTimelineTest`: `a stop's words decided while a newer line is under way join it, and wait for its end` | M2 |
| 3 | Nor does a newer stretch's ignore (begun over the next reply) swallow them, and sending them keeps that ignore | `a stop's words survive a newer stretch over the next reply` | M3, M3b |
| 4 | The card hold is renewed by a turn begun inside it that ends after it, and a reading already queued waits it out | `BargeInCardsTimelineTest`: `a turn that crosses the hold's end renews it` | M4a, M4b |
| 5 | Stopping a card only told (a call started locked) holds the next one too; "stop, yes" there stays an ordinary turn | `a stopped card that is only told holds the next one too` | M5 |
| 6 | The hold is capped at 60 s from the stop (`StopHold.CAP_MS`) | `a talkative call still reads the card a minute after the stop`; `after a stop, the queued reply waits past his turns, but not past a minute` | M6 |
| 7 | After any stop, replies to turns sent before it wait out the same hold; a reply to a turn said after the stop plays as usual | `after a stop, the next queued reply waits for a gap`; the minute test above | M7 |
| 8 | `CallService` proof docs: nothing billed only with the judge chain off | — | — |
| 9 | `docs/dev.md`: call replies play as `USAGE_VOICE_COMMUNICATION` | — | — |
| 10 | His reply plays before a waiting card only if it comes within the hold (`SpokenApprovals.STOP_HOLD_MS` KDoc, `docs/dev.md`, T-217's proof README) | — | — |
| 11 | Disclosed, not changed: with no punctuation a tail run into his request stays ("hold on a second what about Friday" sends "a second what about Friday"); stripping it would also cut "hold on a bit slower please" | row in `InterruptionRulesTest` | — |
| 12 | Enrolling removes nearly all of the unenrolled losses; two rare cases stay (a stop too short to judge counts as another voice; a false accept of the reply's voice) | — | — |

`mutations.txt`: 9 of 9 caught.

## Suites

At `fcb82ec3`, Mac lane, one lock: `:call:test` 480 tests, 0 failures; `:app:testDebugUnitTest` 1301 tests, 0 failures. `plugin/test.sh` not run: nothing under `plugin/` or `contract/` changed.

## Not checked

The hold's lengths (10 s, capped at 60 s) are provisional and unmeasured on the phone. No device run: the timelines are synthetic.
