# T-313 — correct a request during a direct call

The synthetic examples use stand-in bots and effects. No recording, device, live model or deployment is needed. The PR and tracker receipt record the exact final revision, counts and remaining gaps.

## Unattended checks

On bjslab, run from the repository root in a full Git checkout with Android SDK 37.1 and Hermes Agent importable.

```sh
cockpit resources run --profile local-small --wait 5400 -- env COCKPIT_RADIO_CONFIG=/nonexistent app/build.sh --continue \
  :call:test --tests '*Correction*' --tests '*BargeIn*' --tests '*HandsFree*' \
  --tests '*OwnVoice*' --tests '*QueuedReplies*' \
  :app:testDebugUnitTest --tests '*CorrectionRoutesTest' --tests '*SpokenAnswersTest' \
  --tests '*StopOutcomeTest' --tests '*TakeBackTurnTest'
cockpit resources run --profile local-small --wait 5400 -- env COCKPIT_RADIO_CONFIG=/nonexistent app/build.sh --continue :call:test :app:testDebugUnitTest :speech:testDebugUnitTest
cockpit resources run --profile local-small --wait 5400 -- plugin/test.sh -rs
```

All three commands must exit 0. The plugin run must include all three cases in `test_correction_stop_hermes.py`. A run that skips the Hermes Agent adapter tests cannot establish the stop outcomes.

## What distinguishes a pass

| Criterion | Observable checks |
| --- | --- |
| 1. First word | `CorrectionTimelineTest` ducks on speech start. “Stop, don’t” and “send that email” reach the bot as one correction, even if the second transcript beats the interruption verdict. Friday precedes Saturday. Only the original reply is cut. “Mm-hm”, another voice and echo do not cut it. `CorrectionRoutesTest` drives the runtime with a held synthetic reply, fake communication devices and a fake audio front on Bluetooth SCO and speaker. It checks the selected route before and after the correction, one duck, a cut, and the exact words sent. |
| 2. Which request | `CorrectionRulesTest` and `CorrectionWorkTimelineTest` check that only the named job receives a stop. A second job survives, also when it belongs to the same bot. A retry, repeated completion and repeated stop answer produce one replacement. An obsolete queued reply never resumes. |
| 3. Stale answers | `SpokenAnswersTest` decodes both recorded card kinds including their run ids. The work timelines reject a late card, a late yes verdict and a yes racing the gate. They check one fresh approval, a re-ask, a denial, and no approval on a locked start. |
| 4. Actual outcome | `StopOutcomeTest` checks the runtime’s result mapping. The plugin tests issue HTTP stops against the real adapter base class and count synthetic effects independently. The counts are 0 for a timely signal, 1 for an already finished job and 1 for an unavailable stop. A separate timeline makes an effect survive a signal. The call may report the signal but cannot claim cancellation or reversal. A local send error and a different bot’s response cannot release a waiting replacement. |

## Regression evidence

Lane A’s initial red runs are in `red-criterion-1.txt` and `red-criteria-2-4.txt`. Its pre-integration switches are in `mutations.txt`. Those counts predate #56.

The first integration probe failed 6 of 83 call checks and 2 of 10 app checks. It sent only “don’t”, reversed Friday and Saturday, lost a later line, repeated a replacement and approved an obsolete card. The recorded streams lost both card run ids. The expanded work probe failed 6 of 21, including a yes reaching the old card before the addressing verdict, a lost unrelated approval, and a replacement released at 5.30 s instead of 9.27 s by either the wrong bot or a local send failure.

## Review regressions

The first review probe on `de0d1252` failed 6 of 51 checks. The call lost “send” from a correction, joined two turns across “send now”, missed a multiword address, accepted an old question answer and skipped a fresh reading. The initial two-bot fixture also asked Rose before switching to her. The corrected control first switches to Rose, has her ask, then addresses the correction to Otto. It checks her own timer effect. Two further failing cases put the next transcript after the command verdict and the old answer’s transcript after admission.

Run the focused command above. In `CorrectionTimelineTest` both stretches start before the Stop verdict and each voice check still applies. PlaysOn and a different reply leave them ignored. A replayed command ends its own turn even if the next transcript is still pending. In `CorrectionAdmissionTest`, choices and free text reach neither the old card nor the next request while admission waits. Rejection requires a new reading and a fresh answer. A closed card never returns. `CorrectionRulesTest` checks complete, overlapping and partial bot names in both targeting and cancellation.

In an isolated copy of the old plugin fixture, delaying the synthetic HTTP stop by 500 ms failed two of three tests. The 300 ms effect ran before the request. The fixture now gates the effect with an event. Release it after the interrupted run ends, before the already-finished check, or after the unavailable response. To check sensitivity, release and await the effect before all three requests in a disposable copy. Both the timely and unavailable cases must fail.

### A correction already waiting when the original times out

On `430c0921`, six checks failed in `CorrectionAdmissionTest`. The original sent at 2.35 s lost its identity at the 20 s start deadline while its correction waited from 21.35 to 25.15 s. Removing the timeout guard reproduces the missing stop. The test checks starts on both sides of admission, including replay, and one replacement only after the targeted stop response. An actual completion instead reports that the run finished, even without a spoken reply. A conflicting run, wrong bot, restart or local send error cannot settle the stop. Rejection releases the original deadline. A judge timeout uses the phone rules once. A separate case crosses the three-minute quiet limit.

### Two changes that name the same original job

Run `CorrectionAdmissionTest` with the first command above. An enrolled speaker finishes two changes before the first addressing verdict at 11.15 s. The stop response arrives at 11.25 s and the second verdict at 14.95 s. On `7ebb9f09` a retry, a cancellation and a different revision each reached the backend as a fourth job. With the guard, only the first admitted change may act on that original. A later admitted change to the same job prompts for fresh instructions. Check the sends, stop identity, history, spoken response and one effect each for the email and the untouched timer.

In a disposable copy, remove the mark on queued lines, broaden it to every queued target, then suppress the spoken explanation, one change at a time. The stale-send, different-job and explanation checks must respectively fail. Restore the original files and run again. The fresh correction control names the email explicitly. The original test stopped the replacement timer because both requests contained “instead”. Keep both timer phrasings. Counting “instead” as a job name must fail the shared-word control. It can still point back to the latest request when no job is named.

## Outside this proof

The two routes use synthetic inputs. Physical duck latency, acoustic echo, voice-print accuracy and locked S23+ Bluetooth behaviour remain unmeasured. T-314 owns the human call. The tests do not exercise a paid judge or send a real request to a bot. The provisional marker rules and limits are in [the development guide](../../dev.md#corrections-t-313).
