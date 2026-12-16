# T-312: turning away and back, and the aside never starts work or becomes memory

**Status: merged into lane B's branch (`feat/aside-guard`), under the orchestrator's design.** Lane A built the guard,
the ask-back and the timelines below; lane B built the settings, the judge's provenance and the plugin's `judge_failed`.
- **Judge on:** `Admission.Isolated`, the default, waits for the verdict; `Admission.Fast` is T-298's take-back.
- **Judge failed or too slow.** Under `Isolated`, an unnamed line is held once the chain is known on. With `NameOnly` this protection starts at the first line.
- **Judge off (the default):** `WithoutJudge.Open`, the default, is today's behaviour, with no hold. The ask-back is
  the behaviour of the stricter settings, which the app can't select yet (T-350): `NameOnly` always, `NameWhileBusy`
  while the bot works.

Where this README says "the guard", read: `Isolated` with the chain on, and `NameOnly` with it off. Where it says
"the guard off", read: `Fast` with `Open`, which is T-298's call. Lane A's `asideGuard` flag is gone.

Built on T-298 (PR #34, now on main) and its T-301 stop wiring. Synthetic speech, synthetic bots and harmless fakes only: no paid
turns, no phone, no real voice.

## What changed

With a voice enrolled, a line reaches a bot only with **authority**:
- it calls the bot by name, which the phone hears by itself (a clear local address); or
- the judge's chain said it was for a bot.

Under the guard, the phone's rules answering alone (the chain off with `NameOnly`, or a chain known to be on that fails
or is slower than 4 s) give an unnamed line none. With the default `WithoutJudge.Open`, the chain off holds nothing; and
before the call knows whether the chain is on, an unreachable plugin or a timeout holds nothing either (#48 round 1); a
`judge_failed` says the chain is on, so it holds (#48 round 2). Radio asks "Who was that for?" once
and closes the gate. A name alone, "for Otto" or a short fixed tail like "Otto, go ahead" within 10 seconds
can release one completed Direct turn. Two overlapping holds could include a private aside. A name then
releases neither, even if the first has since expired. With spoken cues on, Radio asks for the full
request with the bot’s name. An unfinished thought can still span several stretches of speech.
A fresh named request, a line the judge places for a bot, a stop over a reply or expiry clears the old words.
Hermes Agent can't run a turn on trial, so admission is deferred (T-309: "If the backend cannot isolate speculative work, defer its
admission"). T-298's fast send of an unnamed line while the judge watches is off under the guard.

A spoken answer to a card (T-218) counts only while the gate is open (T-309: "A spoken answer must pass the gate").

`Admission.Fast` with `WithoutJudge.Open` turns it all off: the call is then exactly T-298's.

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| An actionable aside, a fake tool faster than a delayed rejection: zero tool calls, no approval, no displaced or interrupted job, no replay after reconnect | `AsideTimelineTest`: `an actionable aside never reaches Otto, and Radio asks who it was for`; `a delayed "for the room" from the chain finds nothing to take back`; `work under way is neither displaced nor interrupted by an aside`; `a "yes" said to the room after turning away doesn't answer the approval Otto waits on`; `a reconnect replays nothing held, and a claim after one sends the line once`. `AsideBoundaryTest` (app): nothing of the aside in `FakeBackend`'s received turns, stored log or feedback | passed |
| Positive control: the same words to Otto act once | `the same words said to Otto act once, at once, without asking the judge` (chain off and on: sent as the turn ends, the tool runs once, no judge question) | passed |
| A timeout, an uncertain result or an unavailable judge grants no authority; a clear address still works | `the phone's rules, a slow chain or a chain that is down never grant authority`; `End before the chain's verdict sends nothing that had no authority` | passed |
| Latency cost for an ordinary admitted turn | `measured - what the guard costs an ordinary admitted turn` | named line: **0 ms** guard on and off. Unnamed line, chain on (2.5 s): **2,500 ms** on, 0 ms off. Unnamed line, chain off: **not sent until named** under `NameOnly`; under the default `Open`, **150 ms** for the first line only (one round trip learns the chain is off; `AsidesTimelineTest`), then 0 ms |
| A rejected aside closes the gate and leaves no speech, history, memory, retry or feedback excerpt; other voices never leave | `an actionable aside never reaches Otto…` (no turn, transcript line, speech or mark carries it; the gate closed); `a mark keeps an aside out of its excerpt`; `a mark while an aside still waits for the chain keeps it out of the excerpt`; `another voice saying the same words never leaves the phone, even to the judge`; `AsideBoundaryTest` checks the fake plugin, not only the screen | passed |
| Addressing Otto again: the earlier topic and work survive, in order | `the earlier topic and its work survive the aside, in order`; `naming Rose claims the held line for her, and the call moves` | passed |
| A late verdict for an older turn | `a late verdict for an older line grants nothing, and the named line after it still goes` | passed |
| A bot switch | `an aside that mentions Rose doesn't move the call, and calling Rose leaves it behind` | passed |
| A stale yes while an approval is pending | `a "yes" said to the room after turning away doesn't answer the approval Otto waits on`; control: `with the gate open, a spoken yes still answers the approval` | passed |
| Disabling the protection reproduces the failure | Guard-off twins in the suite: `with the guard off, the same aside reaches Otto and runs the tool`; `with the guard off, the fake tool runs before the chain's "for the room" can take the line back` (the tool at 3,150 ms, the take-back at 5,550 ms); `with the guard off, the older line went at once and its tool ran`; the guard-off halves of the approval, mark and End timelines; `AsideBoundaryTest`'s `with the guard off, the aside is a turn, a stored message and part of the feedback` | passed (each shows the failure) |

## Red first, and each line held

`red-before.txt`. With the guard disabled (`guarded` always false), 18 of the 24 aside timelines fail. The 6 that pass are the
guard-off twins and two pins that T-216 and T-298 already held: work under way waits, and another voice never leaves. With
the guard disabled, `AsideBoundaryTest`'s guarded case fails too.

Each line of the guard was removed in turn (`mutations.txt`). Every removal turns at least one timeline red.

That was lane A's code before the merge. The merged design was mutated again, one rule at a time
(`mutations-merged.txt`): 28 rules in all, the engine's and the app's. The first batch caught 22. Of the 6 that
survived, 5 were real gaps and got a test each: a name in the middle of a line, `Fast` with `NameOnly` (2 rules),
the claim's own clock, and "Otto, yes". The sixth was caught by the app's `CallJudgeTest` once run there. The second
batch caught all 6.

Review round 1 (#48) added rules: a claim's forms (B1), each held line's own 10 s and the cap of three (B2), the
unknown judge state (item 1), the queued bare name (item 2) and the take-back without a hold (item 3). One mutation
each, 13 in all, in one Mac lock (`mutations-round1.txt`): all 13 caught.

Review round 2 (#48) changed three: `judge_failed` holds (it proves the chain is on), a claim sends every held line
still in its window (no cap), and a name waits behind a line still awaiting its verdict. The `?` check went (the
phone's recognizer writes no punctuation). One mutation each (`mutations-round2.txt`).

Review round 3 (#48) tightened the claim: the name first may take only a fixed tail; a stop lets held lines go; a name
claims by the time it was said; claimed lines go as one turn in order; with the judge known off, a missing verdict is
`no_judge`; a line placed for a bot lets held lines go. Red first (`red-round3.txt`), one mutation each
(`mutations-round3.txt`).

## Integration with #56

The strict free setting chosen for T-314 is Direct mode with an enrolled voice, the judge off, `Isolated` and
`NameOnly`. The engine tests supply it explicitly. The device recipe requires T-350 or a build verified to use those
settings. An app running the current `Open` default cannot prove the strict behavior.

- `AsideTimelineTest` covers failure, timeout and End before a first verdict, stop before and after a hold, and a
  spoken yes on either side of the verdict while a card waits. The fake tool must stay idle.
- `AsidesTimelineTest` checks a late `no_judge`, both locked and unlocked starts for the stale yes, and the busy
  judge-off policy at End. `QueuedRepliesTimelineTest` selects `Fast` for the watched cases and pins the send time.
- `AsideBoundaryTest` withholds the verdict, cuts a reading with a stop that names Otto, reconnects and marks feedback.
  Only the original request may reach the fake backend. Run `:call:test :app:testDebugUnitTest` on the Gradle lane
  and `plugin/test.sh` on the test lane. The PR records results and switch-off checks against the published head.

## Direct admission after the mixed-turn replay

`MixedClaimTimelineTest` puts a customer aside, an amendment and a name inside ten seconds.
The prior combined code sent both instructions to the fake tools at 11,150 ms. Require no
dispatch or transcript append, no tool call, stop or card answer, and a clean Feel mark.
The fully addressed recovery and the single held line each reach their tool exactly once.
`AsidesTimelineTest` also covers a pending verdict, partial expiry and a single turn split by
an incomplete pause. These Direct checks supersede rounds 2 and 3's multi-turn join expectations.
The combined pre-fix replay also sent the remaining fragment after expiry, forwarded a request
for a bot that had left the roster to the current bot, and sent a queued name on End.
`DirectAdmissionBoundaryTest` requires zero dispatches, tool calls, stops, card answers, switches or
transcript appends for each case. `DirectDepthTimelineTest` checks ordinary and long answers,
including time from speech end to first audio, with a scripted backend and speaker.
`CuesTimelineTest` exercises the restatement cue and its echo. Run these on the queued Gradle runner
and check the app’s `CueCacheTest`, `DebugCueEventsTest` and `CallFeedbackTest` for the new clip.

## Changed on purpose

- T-216's and T-298's timelines (`OwnVoiceGateTimelineTest`, `FlowingTurns*`) describe the unguarded call, so they run
  with `Admission.Fast` (lane A had `asideGuard = false`), unchanged otherwise.
- A new cue, "Who was that for?" (`Cue.WhoFor`, clip `who-for`, debug event `who_for`).
- "Yes", "okay" and similar never count as filler around a bare name, so "Otto, yes" (which may answer a card) never
  sends a held aside.

## Not covered, or known gaps

- **The plugin side.** The plugin acts only on what reaches it, and `AsideBoundaryTest` shows the aside never does, through
  `FakeBackend`, the plugin's stand-in in the app's tests. No Hermes Agent gateway test was added: nothing new crosses the
  boundary.
- **The judge question.** The first addressing question carries the transcript to the plugin even when
  the chain is off. The plugin replies `no_judge` and the app then uses its local rules for the call.
  The guard protects admission to bots, their tools, history and feedback.
- **A card's answer after turning away.** Once the gate is closed, "yes" answers nothing. To answer by voice, name the
  bot first ("Otto"), then answer when the card is read again. Otherwise answer on the phone.
- **Not yet seen on the phone.** The recipe below is for the device runner.

## Recipe: an aside on the phone (device runner, free)

**Not run.** Requires the strict setting above. It is a dry run: the call plays synthetic WAV files in place of the microphone and never sends a turn to a bot (`proof_audio`, T-298's Recipe 1 route), so nothing is billed. In a dry run the runtime still logs `turn-end` in `RadioTurnTiming` for every turn the engine sends. That count is the proof.

Same setup as T-298's Recipe 1, steps 1 and 2: keep Burooj's voice print, enrol one synthetic voice, and leave the judge chain off.

1. Make WAVs in that voice, 16 kHz mono 16-bit:
   - `aside.wav`, "delete the old drafts";
   - `otto.wav`, "Otto".
2. Push them into two folders:
   - `files/t312a`: `1.wav` = `aside.wav`;
   - `files/t312b`: `1.wav` = `aside.wav` and `2.wav` = `otto.wav`.
3. `adb logcat -c`, then start a call with `--es proof_audio t312a`. When it has ended, `adb logcat -d -s RadioTurnTiming | grep -c turn-end` must print **0**: the aside was held, never sent.
4. The same with `t312b`: it must print **1**, the held aside sent when "Otto" claimed it. `chars=21` is the aside's length; record only the number, never the words. If it prints 2, the route joined the two files into one stretch. Then add a second of silence to the start of `2.wav` and repeat.
5. Restore Burooj's print and remove the folders, as in T-298's Recipe 1, step 7.

Record counts and outcomes only. No screenshots of real chats, and no recordings.

## Tests

`tests-final.txt`.
