# T-217: barge-in, proofs

Branch `t-217-barge-in`, stacked on `t-298-flowing-turns` (#34). Built and tested on the Mac with `radio-mac-gradle`. Nothing ran on the phone: each device proof below is **not run: device run after 2 am by the device runner**, with its recipe. The car check is `proof: human`.

## What changed

In a hands-free call, Burooj can talk over a reply. The Feel page's "Talking over a reply" chooses how:

- **Duck and decide** (the default). The reply turns down in the same event that says his speech began. Once the stretch's transcript is in:
  - another voice (the own-voice gate), nothing said, or only the reply's or a sounding cue's own words heard back restore the volume, and the judge is not asked;
  - anything else goes to the judge (`JudgeQuestion.Interruption`).

  The judge's answers:
  - "stop" cuts the reply and listens, and what he asked for after the stop phrase is his turn;
  - anything else ("mm-hm", another speaker) restores the volume.

  Past the judge's 4 s, the phone's rules decide.
- **Stop at once.** The reply ducks as he speaks, and once his words are in it is cut, whatever they are, with no judge. Nothing said, another voice, or the reply's or a cue's own words heard back restore it, as with Duck and decide (round 2).
- **Let it finish.** Speech over a reply is ignored, as before T-217.

The judge chain answers only who a line was for, so every interruption is decided on the phone today, by `InterruptionRules`. **Provisional:** only a stretch that begins with a stop phrase (stop, wait, hold on, hang on, hold up, pause, never mind) cuts the reply. Anything else restores it, so a sentence of his that starts some other way is lost, as all speech over a reply was before. The other choice would let a TV or a passenger cut every reply. This is noted on T-217 with how to reverse it.

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| Ducks within one frame of his speech | `BargeInTimelineTest`: `the reply ducks within one frame of Burooj's speech` (0 ms after `SpeechStarted`; a frame is 32 ms) | passed |
| "mm-hm" restores the volume | `"mm-hm" restores the volume, and the reply plays on` (ducked at 6.0 s, restored at the judge's answer, 7.35 s; never cut; not sent) | passed |
| "stop" cuts and listens | `"stop" cuts the reply and listens` (cut at 7.35 s, then listening; the next line is sent); `"stop" said with the next words keeps them as his turn` (cut at 8.45 s, "what about the weekend" sent with the cut) | passed |
| Another speaker is ignored | `another speaker is ignored` (restored when the gate says another voice, 8.05 s; the judge never asked) | passed |
| The bot's own reply with no one talking logs no duck | `the bot's own reply, with no one talking, never ducks`; `the reply's own words heard back restore it, unjudged and unsent`; `a cue's own words heard over the reply restore it, unjudged` | passed (engine). On the phone: Recipe C |
| A slow judge | `a slow judge leaves the phone's rules to decide` (the rules cut at 4 s; the chain's late "mm-hm" is ignored) | passed |
| The switch | `with barge-in off, speech over a reply is ignored as before`; `"stop at once" cuts the reply as soon as Burooj speaks`; `FeelScreenTest`: `the barge-in switch is kept, and a call runs with it` | passed |
| The phone's rules | `InterruptionRulesTest` (11 at the round-3 head; 6 in round 1): stop words, what follows them, backchannels, everything else, the reply's own words, the fallback judge, and the round-2 and round-3 rules below | passed |
| The front turns the reply down and back | `VoiceFrontDuckTest` (3): duck and unduck on the playing track; a reply ducked before its first audio starts down; the next reply starts at full volume. Each fails when its line is removed | passed |
| Duck latency on the phone: speaker, Bluetooth | Recipes A and B | not run: device run after 2 am by the device runner |
| A long reply on the speaker, no one talking, no duck | Recipe C | not run: device run after 2 am by the device runner |
| In the car over Bluetooth | Recipe D | `proof: human`, not run |

**Red first.** `red-before.txt`: the 10 timelines against the engine before this change, with only the new setting and the harness's volume record. 8 failed on their assertions. The 2 that passed are guards that held before and must still hold: no duck with no one talking, and barge-in off.

**Changed on purpose.**
- `CuesTimelineTest` R3: its leak, heard over a reply, is now put to the judge. The test's judge is now the phone's rules, as in a call with the chain off. The turns it sends are unchanged.
- `UnhandledActionLogTest` no longer uses `DuckPlayback` as its example of an action with no adapter.

Totals at the T-217 head, with #34's newest head merged in: `:call:test` 344 tests, 0 failures; `:app:testDebugUnitTest` 1218 tests, 0 failures.

## Round 2 (PR #42)

Both reviews said not ready. What changed, each with a test that failed first (`round2/red-before.txt`: 14 tests, 14 failed on their own assertions):

| Finding | Now | Tests |
| --- | --- | --- |
| Opus 1: the reply's own words, misheard, starting with "No, wait", cut it and were sent as his turn | The echo rule below: "no wait tuesday is try" against "No, wait, Tuesday is dry" is echo. Restored, nothing sent | `the reply's own words misheard, starting with a stop phrase, never cut it and are never sent`; `InterruptionRulesTest`: `the reply's words misheard are still its echo, a bare stop never is` |
| Sonnet 1: his bare "wait" was swallowed as echo when the reply said "wait" | A bare stop is never echo | `a bare "wait" cuts a reply that says "wait" itself` |
| Sonnet 2: words after the stop went to the bot ("a second", "talking", "wait wait") | The tails are part of the stop; what is left is sent only if it is more than filler | `a stop said with the usual tails cuts the reply and sends nothing`; `a stop said with the usual tails leaves nothing to send` |
| Opus 2, Sonnet 3: a stretch that lost its gate left the reply ducked, and a later line was sent twice | The gate closing, or hands-free or the style changing, drops the stretch and restores the reply. A barge-in claims only the stretch that began with its duck (within 600 ms) | `another app taking the audio mid-stretch …`; `hands-free switched off mid-stretch …` |
| Opus 4: a late "stop" cut the next reply | A stop cuts only the reply that ducked | `a "stop" decided after its reply ended never cuts the next one` |
| Sonnet 4: "Otto, stop", "please stop", "um, stop" were missed | Lead-ins: okay, ok, no, oh, um, uh, er, hey, please, sorry, actually, radio, and the call's bot names, up to five | `"Otto, stop", "please stop" and "um, stop" cut the reply`; `a stop after the common lead-ins still cuts` |
| Sonnet 5, Opus 6: the stop list | One list: stop, wait, hold on, hang on, hold up, pause, never mind. "Cancel that", "enough", "quiet" and "shush" are gone: they are said to people in the room, or mean "undo", which is the bot's to hear | `words said to the room are not stop words` |
| Sonnet 7: "Stop at once" had no echo or cue guard | It ducks, then cuts once the words are in, with the same guard | three `"stop at once" …` timelines |
| Sonnet 8: "Let it finish" | Its help text says saying "stop" does nothing | Feel help text |
| Both: `GO_ON` and `Backchannel` changed nothing | Cut. The answer is `Stop` or `PlaysOn` | `anything else, a backchannel too, leaves the reply playing` |

**The echo rule** (`InterruptionRules.echoOf`):
- a bare stop (a stop phrase with nothing to send) is never echo, even when the reply said those words;
- a stretch of one or two words is echo only as an exact run of the reply's words;
- a stretch of three or more is echo when more than two thirds of its words are the reply's, in order.

Round 3 replaced this rule (below): as it stood, it swallowed his own stop-led correction that repeated the reply.

**Mutations.** `round2/mutations.txt`: ten guards removed in turn; each makes a test fail (M8 only after a timeline was added for it).

**Not this round** (noted on T-217 and T-313): the stop-words-only rule for enrolled calls; the window where his words after a stop are lost to a newer stretch (Opus 3); a bare "stop" whose voice check is inconclusive (Opus 5); replies parked behind a cut one still playing (Sonnet 9); the live voice's own player (#36).

## Round 3 (PR #42)

Opus said not ready, Sonnet ready. What changed, each with a test that failed first (`round3/red-before.txt`):

| Finding | Now | Tests |
| --- | --- | --- |
| Opus 1 (blocker), Sonnet 1: round 2's echo rule swallowed his own stop-led correction that repeated the reply, enrolled or not ("wait, book the flight to Boston on Saturday" over "Should I book the flight to Boston on Friday…": not cut, nothing sent) | With a voice enrolled, a stretch the gate let through is never echo. With none, a stop-led stretch is echo only if the reply itself says that stop phrase, followed by the stretch's next word (or one a letter off) | the flight and email corrections, each enrolled and not; `his voice, verified, questioning the reply's own "wait" cuts it`; two `InterruptionRulesTest` rules |
| Opus 2, Sonnet 2: a short misheard echo ("wait tuesdy", "never mind tuesdy", "no wait tuesdays") cut the reply and sent the slip | The same anchored rule, with a word a letter off counting as the reply's | `a short echo of the reply's own stop phrase, misheard, never cuts it and is never sent` |
| Opus 3: "wait, that is wrong" sent "is wrong" | "it", "that", "there", "now", "right now" and "up" are a tail only with nothing of his after them | `a stop said with the usual tails leaves nothing to send` |
| Sonnet 4: "right now", "a bit", "up" went to the bot | They are tails ("up" and "right now" only at the end). "Shut up" is still not a stop: "shut" is not on the stop list, and the list is unchanged | the same |
| Opus 4, Sonnet 3: "stop" over a card's reading had it read again | A stop ends the reading and leaves the card on the phone, not read again. "stop, yes" over a card he could answer by voice answers nothing and goes to no one; over one he can't, "yes" goes to the bot as an ordinary turn (pinned). A request said with the stop ("stop, what's on my list today") goes to the bot; before, it was kept from the bot and the card read again | `BargeInCardsTimelineTest` (4) |
| Sonnet 5: a duck with no segment stayed at 0.2 volume until the reply ended | A 10 s watchdog gives the volume back (`BargeIn.DUCK_WATCHDOG_MS`, with its reason). The stretch stays claimed, so a stop among words that come later still cuts | `a duck whose words never come gives the volume back after the watchdog`; `a stretch longer than the watchdog still cuts the reply once its words are in` |
| Sonnet 6: this README's test count | Fixed above | — |

**The echo rule now** (`InterruptionRules.echoOf`):
- with a voice enrolled, the own-voice gate has already said the stretch is his: never echo;
- with none, a bare stop is never echo, even when the reply said those words;
- a stretch that begins with a stop phrase is echo only if the reply says that phrase, followed by the stretch's next word or one a letter off it, and more than two thirds of the stretch's words are the reply's, in order;
- any other stretch (it can't cut by the phone's rules; this is for "stop at once" and the judge chain): one or two words only as an exact run of the reply's, three or more with more than two thirds of them the reply's, in order.

**What this gives up.** Said plainly:
- **Round 2's blocker is gone.** His stop-led words are never taken for the reply's echo with a voice enrolled, and unenrolled only when the reply itself said the same stop phrase with the same next word.
- **Unenrolled, a stop that copies the reply's own stop-led words is still lost.** "wait, Tuesday is dry?" over "No, wait, Tuesday is dry" plays on, and the question is never sent. Words alone can't tell it from the reply heard back. Enrolling his voice removes this.
- **Unenrolled, a reply's own bare stop heard back word for word cuts it.** "No, wait." with nothing after it, leaked past the canceller, is taken for his stop.
- **Unenrolled, a short echo with a slip of more than a letter still cuts.** "wait thursday" for "Wait, Tuesday" cuts the reply and sends "thursday". The short echo case is narrower than in round 2, not closed.

Recipe C counts how often the canceller leaks at all, which is how often any of the unenrolled cases can arise.

**Mutations.** `round3/mutations.txt`: nine guards removed one at a time, each half of the echo rule included; all nine make a test fail.

Totals at the round-3 head, with main `a47d172e` merged in: `:call:test` 447 tests, 0 failures; `:app:testDebugUnitTest` 1272 tests, 0 failures (Mac lane).

## Round 4 (PR #42)

Opus said not ready, Sonnet ready. Both found the same bug. Main `b9fb1dee` (#43, T-310) is merged in. What changed, each with a test that failed first (`round4/red-before.txt`):

| Finding | Now | Tests |
| --- | --- | --- |
| Opus 1 (blocker), Sonnet 4: a bare "stop" over a card's reading left a mark that swallowed his next yes, no or "okay", whenever it came | The mark is tied to the stretch that stopped the reading: only that stretch's own words are checked against the card. Any later turn ends it, and so do the card closing and its bot restarting | `after a bare "stop" over a card, a later yes or no is an ordinary turn for the bot` (yes at 7 s, yes at 9 s, no at 7 s, a request at 7 s); `the stop's mark goes when its card closes`; `… when its bot restarts`; `the stop's own words are still kept from the bot while its card is open` |
| Opus 4: "stop, yes" over a card with a second one waiting reached the bot, and the second card was read straight after the stop | A stop ends readings: cards waiting are held 10 s from the stop and from each turn of his since (`SpokenApprovals.STOP_HOLD_MS`), then read at the next quiet moment. "stop, yes" goes to no one | `"stop, yes" over a card with a second one waiting goes to no one, and the second waits for a gap`; `after a stop, the next card waits until his turns have left a gap` |
| Sonnet 3: tails stripped anywhere garbled his request ("stop talking about the weather" sent "about the weather") | A tail counts only where it ends the stretch or a clause | rows in `a stop said with the usual tails leaves nothing to send` |
| Both: what is lost with no voice enrolled was stated too narrowly | `docs/dev.md`, the PR body and the list below say it plainly | — |

**The hold's gap: 10 s.** After a stop, the next card waits until 10 s have passed since the stop and since his last turn, and then for the call to be quiet. That leaves room for what he stopped it to say. His turn's reply plays first only if it comes within the hold, because a card is read only when nothing plays; a slower reply may follow the card. (T-355 renews the hold for a turn that crosses its end and caps it at 60 s from the stop.)

**What is lost with no voice enrolled.** Enrolling his voice removes nearly all of these. Two rare cases stay: a stop too short for the own-voice check to judge counts as another voice, so the reply plays on; and if the check takes the reply's own voice for his, the reply's words can cut it and be sent as his turn (T-355).
- his stop is lost when the reply says the same stop phrase followed by his next word anywhere, not only at its start: "stop the timer now" over "I'll stop the timer at five";
- a correction that opens with the reply's own stop phrase and next word and changes a word or two is lost: "wait, tuesday is wet" over "No, wait, Tuesday is dry";
- the reply's own words can still cut it and be sent as his turn when the next word after the stop is misheard by more than one letter, by any letter in a word under five letters ("wait rein is coming"), or a contraction comes back expanded ("it is" for "it's");
- a reply's own bare "No, wait." heard back word for word cuts it.

**"Shut up"** stays off the stop list: the orchestrator's call, recorded for Burooj to change once he has tried it.

**Mutations.** `round4/mutations.txt`: six guards removed one at a time, all caught; R1 to R3 are the three rules that clear the stop's mark.

**Merging main** (`b9fb1dee`, T-310): its feedback fixture now carries the `barge_in` setting the app sends (`contract/fixtures/v0/feedback-timings.json`, and the plugin's check of it).

Totals at the round-4 head: `:call:test` 471 tests, 0 failures; `:app:testDebugUnitTest` 1301 tests, 0 failures; `plugin/test.sh` 682 passed, 1 skipped (Mac).

## What the device recipes measure

`RadioTurnTiming` logs `barge-in duck afterSpeechMs=N`: the time from the front saying speech began to the reply's track being turned down. That is the phone's own part. It leaves out:
- the voice-activity detector's onset, which comes before the front says speech began;
- the output path after `setVolume`: the speaker's buffer, and over Bluetooth its codec, usually 100 to 200 ms more.

Hearing that whole path needs a person, which is why Recipe D exists.

All recipes are free. `--es proof_reply TEXT` (debug builds only, new here) makes the call a dry run whose bot answers every turn with TEXT a second later. No bot run happens and nothing is billed. The microphone stays the input. Use one synthetic voice from a laptop about a metre from the phone (for example macOS `say -v Samantha`), never a recording of Burooj.

Before each recipe, set Burooj's voice print aside, so the laptop's voice isn't turned away as another voice. Afterwards, put it back:

```sh
adb shell run-as dev.burooj.cockpitradio mv no_backup/own_voice/voice-print.json no_backup/own_voice/voice-print.json.keep   # "no such file": nothing to restore
# … the recipe …
adb shell run-as dev.burooj.cockpitradio mv no_backup/own_voice/voice-print.json.keep no_backup/own_voice/voice-print.json
adb shell am force-stop dev.burooj.cockpitradio   # then check the Feel page still says he is enrolled
```

The call to start, with a reply about 25 s long:

```sh
adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService -a dev.burooj.cockpitradio.action.START_CALL \
  --es bot otto --es name Otto --es proof_reply "'Monday is sunny and warm. Tuesday brings light rain in the afternoon, clearing by the evening. Wednesday and Thursday stay mild and dry, with a light breeze from the west. Friday turns cooler, and the weekend looks bright, with a chance of showers on Sunday morning.'"
```

## Recipe A: duck latency on the speaker (device runner)

Needs the S23+ on ADB (`cockpit handbook s23+/capabilities`), the phone lock on bjslab, a debug build of this branch, the Feel switch on "Duck and decide" (the default), and the phone's speaker (no headset connected).

1. `adb logcat -c`, then start the call above.
2. From the laptop: `say -v Samantha "what's the weather this week"`. The reply starts about 2 s after.
3. Five seconds into the reply: `say -v Samantha "mm-hm"`. Expect the reply to dip and come back, and `adb logcat -d -s RadioCall | grep "plays on"` to show one line.
4. Five seconds later: `say -v Samantha "stop"`. Expect the reply to cut.
5. End the call (`… -a dev.burooj.cockpitradio.action.END_CALL`). `adb logcat -d -s RadioTurnTiming | grep "barge-in duck"`: one line for each, with `afterSpeechMs`. Expect each under 32 ms. Record the numbers here, never anything said.
6. Repeat 10 times, and record the median and the largest.

## Recipe B: duck latency over Bluetooth (device runner)

As Recipe A, with a Bluetooth headset or speaker connected and playing the call's audio. The logged number has the same meaning. Note in the record which device it was, and say plainly that the codec's delay is not in it.

## Recipe C: a long reply on the speaker, no one talking (device runner)

The echo check: the reply comes back into the microphone through the speaker, and the echo canceller should keep it out.

1. On the speaker, no headset. `adb logcat -c`, then start the call above.
2. `say -v Samantha "what's the weather this week"`, then nothing. Keep the room quiet until the reply has ended, and 5 s more.
3. End the call. Expect `adb logcat -d -s RadioTurnTiming | grep -c "barge-in duck"` to be **0**, and in `RadioCall` no "plays on" line.
4. Record the count. A count above 0 means the canceller let the reply through. Each such duck should be followed by a "plays on" line, as the reply's words heard back restore it. Record both counts.
5. Repeat at the phone's highest media volume.
6. Repeat with the Feel switch on "Stop at once": the count of `StopPlayback` cuts with no one talking should be 0 as well.

## Recipe D: in the car over Bluetooth (`proof: human`)

Needs Burooj, in the car, with the phone on the car's Bluetooth. Enrolled, the Feel switch on "Duck and decide". This uses real bot turns, so it uses the bots' models as any call does.

1. Ask Otto something with a long answer ("tell me about this week's weather").
2. While he answers, say "mm-hm". The reply should dip, then carry on.
3. Say "stop". The reply should stop at once, and the call should listen.
4. Have a passenger say something while Otto answers. The reply should dip for a moment and carry on.
5. Let a long reply play with no one talking, with the car's radio off. It should never dip.

Note how the dip sounds and how long a "stop" takes to cut. Notes only: no recordings.
