# T-217: barge-in, proofs

Branch `t-217-barge-in`, stacked on `t-298-flowing-turns` (#34). Built and tested on the Mac with `radio-mac-gradle`. Nothing ran on the phone: each device proof below is **not run: device run after 2 am by the device runner**, with its recipe. The car check is `proof: human`.

## What changed

In a hands-free call, Burooj can talk over a reply. The Feel page's "Talking over a reply" chooses how:

- **Duck and decide** (the default). The reply turns down in the same event that says his speech began. Once the stretch's transcript is in:
  - another voice (the own-voice gate), nothing said, or only the reply's or a sounding cue's own words heard back restore the volume, and the judge is not asked;
  - anything else goes to the judge (`JudgeQuestion.Interruption`).

  The judge's answers:
  - "stop" cuts the reply and listens, and what he said after the stop word is his turn;
  - "mm-hm" or another speaker restore the volume.

  Past the judge's 4 s, the phone's rules decide.
- **Stop at once.** Any speech over a reply cuts it, with no judge.
- **Let it finish.** Speech over a reply is ignored, as before T-217.

The judge chain answers only who a line was for, so every interruption is decided on the phone today, by `InterruptionRules`. **Provisional:** only a stretch that begins with a stop word cuts the reply. Anything else restores it, so a sentence of his that starts some other way is lost, as all speech over a reply was before. The other choice would let a TV or a passenger cut every reply. This is noted on T-217 with how to reverse it.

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
| The phone's rules | `InterruptionRulesTest` (6): stop words, what follows them, backchannels, everything else, the reply's own words, the fallback judge | passed |
| The front turns the reply down and back | `VoiceFrontDuckTest` (3): duck and unduck on the playing track; a reply ducked before its first audio starts down; the next reply starts at full volume. Each fails when its line is removed | passed |
| Duck latency on the phone: speaker, Bluetooth | Recipes A and B | not run: device run after 2 am by the device runner |
| A long reply on the speaker, no one talking, no duck | Recipe C | not run: device run after 2 am by the device runner |
| In the car over Bluetooth | Recipe D | `proof: human`, not run |

**Red first.** `red-before.txt`: the 10 timelines against the engine before this change, with only the new setting and the harness's volume record. 8 failed on their assertions. The 2 that passed are guards that held before and must still hold: no duck with no one talking, and barge-in off.

**Changed on purpose.**
- `CuesTimelineTest` R3: its leak, heard over a reply, is now put to the judge. The test's judge is now the phone's rules, as in a call with the chain off. The turns it sends are unchanged.
- `UnhandledActionLogTest` no longer uses `DuckPlayback` as its example of an action with no adapter.

Totals at the T-217 head, with #34's newest head merged in: `:call:test` 344 tests, 0 failures; `:app:testDebugUnitTest` 1218 tests, 0 failures.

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

## Recipe D: in the car over Bluetooth (`proof: human`)

Needs Burooj, in the car, with the phone on the car's Bluetooth. Enrolled, the Feel switch on "Duck and decide". This uses real bot turns, so it uses the bots' models as any call does.

1. Ask Otto something with a long answer ("tell me about this week's weather").
2. While he answers, say "mm-hm". The reply should dip, then carry on.
3. Say "stop". The reply should stop at once, and the call should listen.
4. Have a passenger say something while Otto answers. The reply should dip for a moment and carry on.
5. Let a long reply play with no one talking, with the car's radio off. It should never dip.

Note how the dip sounds and how long a "stop" takes to cut. Notes only: no recordings.
