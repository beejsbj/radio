# T-310: the wait Burooj hears in an Otto call, from last word to meaningful reply

Everything here is scripted or synthetic. No call was made, no phone was touched and nothing was deployed. The device part of criterion 4 is **not run: it needs a device session** (recipe below).

## What a record now says

Per turn (Feel timings, contract `feedback-timings.json`): speech end, turn end, sent, bot start, bot done, when Otto spoke, the answer's own first audio, every cue and progress sound (asked and sounded), playback end (finished, stopped, call ended), stall count and stall time, route and lock, `wait_from` (`speech_end`, or `turn_end` when the start is an estimate), and `missing`: each absent measure with its cause (`not_reported`, `no_answer`, `unspoken`, `call_ended`).

Per mark (`feedback-marker.json`): the turn it was about, the moment (`waiting`, `playing`, `listening`), the mode, route and lock.

The engine records a turn's timing when its playback **ends**, not at first audio, so the stalls and the end are in the same record (`WaitClock`, beside `CallEngine`; the engine itself only routes events through it).

## First audio is a proxy for the ear

`first_audio_ms` is stamped when the voice front starts the track, just before the first answer audio is written. It does not include the mixer or a Bluetooth headset's own latency, so what Burooj hears comes later, never earlier. No estimate of that latency is added. A wait whose start is the turn's end rather than the last word is marked `wait_from: turn_end` and reported apart. Cues and progress are never first audio: they have their own times.

## Criteria

| # | Criterion | Result | Proof |
|---|---|---|---|
| 1 | Replay a synthetic call with a pause, a cue, spoken progress, a delayed answer and a stall; record and report agree; no cue starts the answer clock | **passed** | `WaitTimelineTest` "the wait runs from the last spoken word to the answer's own first audio, with cues, progress and a stall beside it" (the real `CallEngine`, scripted Burooj, backend and speaker); `CallFeedbackTest` "a delayed reply's wait, cues, progress and stall reach the intake as the contract's record" (same engine, through the app's feedback sender to the fake backend, byte-equal to `feedback-timings.json`); `test_feedback.py` takes that fixture through the real intake; `test_feedback_report.py` "the wait is reported apart from the cue and the progress heard before it" reports the same 6870 ms wait, first cue 590 ms and one 1500 ms stall |
| 2 | Turn end, dispatch, bot wait and playback start apart; missing, estimated, normal pause, interrupted, no reply distinguished; proxy stated; no missing value becomes zero | **passed** | `WaitTimelineTest`: no answer, cut short in a stall, unspoken, call ended while playing, a speaker that doesn't count stalls, cues off, estimated start. Report: "a turn with no answer adds nothing to the wait", "an estimated start and a record from before T-310 are kept apart", "a reply whose stalls were not counted is not a reply without stalls". Proxy: this file and `docs/contract/v0.md` |
| 3 | A spoken mark matches call, route, mode, turn, settings; older records read without invented precision; both sides of the contract; one delayed reply through the app | **passed** | `WaitTimelineTest` "a mark says whether Burooj was waiting for the answer or hearing it, and which turn it was", "a mark before any turn names no turn"; `CallFeedbackTest` "a mark says which turn it is about, whether Burooj was waiting, the mode and where the audio went"; `FeedbackCodecTest` (T-310 and T-214 fixtures, and a T-310 marker's T-214 shape); `test_feedback.py` "a record from a T-214 app is still taken and given nothing it did not say" (both old fixtures), plus 14 refused bad turn fields and the bad moments; report "a marker names the turn it was about and that turn's wait" |
| 4 | Locked-playback baseline and speaker comparison, with n, median, tail, misses; scripted apart from device | **scripted: passed. Device: not run, needs a device session** | `scripted-report.py` (below) and `test_feedback_report.py` "locked bluetooth and the speaker are compared with their sample size tail and misses". The earlier device numbers are listed below, labelled |

## Red first, and each protection removed

- `WaitTimelineTest` against the engine before `WaitClock` was wired in: 8 of 10 failed (the two that passed test derived properties).
- `WaitClock` mutations, each restored afterwards: a cue counted as first audio (2 failed); a null stall count read as 0 (1 failed); the timing recorded at first audio instead of playback end (5 failed).
- Plugin: the new intake tests against the old `feedback.py` failed (it refused `turn_id`, `during`, `mode`, `route`, `locked`); all 7 report tests failed against the old `feedback-report.py`.
- App mutations: no T-214 fallback when an old intake refuses the new fields (1 failed: the fallback test); a stall count that wasn't reported sent as 0 (2 failed); a stall under way when the reply is stopped not counted (1 failed: `GapCounterTest`). The app tests were written after the code, so these mutations are their red evidence.

## Scripted comparison (synthetic, not a measurement)

`~/.hermes/hermes-agent/venv/bin/python docs/proof/T-310/scripted-report.py`, from the repository root, builds 20 synthetic turns (10 on the speaker unlocked; 10 over Bluetooth locked, slower render, every third stalling, one cut short, one unanswered), one estimated start, one marker, and the contract fixtures, saves them through the real intake and runs the report. It imports the plugin, which needs aiohttp, so it runs with the Python `plugin/test.sh` uses: Hermes Agent's venv where it is installed; elsewhere, run `plugin/test.sh` once (it puts aiohttp in `plugin/.testdeps`) and use `PYTHONPATH=plugin/.testdeps python3`. Output:

```
wait, last word to answer audio: median 2900 ms, p90 3750 ms, worst 6870 ms (n=20)
wait from the turn's end (estimated start): median 3300 ms, p90 3300 ms, worst 3300 ms (n=1)
first audio, records from before T-310 (start may be the turn's end): median 2070 ms (n=1)
first cue heard: median 590 ms (n=22)
first progress heard: median 1590 ms, worst 2040 ms (n=9)
- route=bluetooth, locked=true: 13 turns, wait median 3500 ms, p90 3850 ms, worst 6870 ms (n=10); stalled 4 of 11; misses 2, cut short 1
- route=speaker, locked=false: 10 turns, wait median 2300 ms, p90 2650 ms, worst 2750 ms (n=10); stalled 0 of 10; misses 0, cut short 0
```

These numbers say only that the report computes what it was given.

## Device measurements that already exist (earlier builds; a different measure)

These are first audio after a reply **arrived** on the phone, from the locked-speech probe, not the wait from Burooj's last word. They are not comparable with the wait above.

- T-231, `docs/research/2026-12-13-locked-speech-speed.md`, locked: microphone + media playback, 10 replies, median 7.3 s, worst 9.8 s; media playback only, 10 replies, median 8.6 s, worst 10.0 s.
- T-231 tracker note, 2026-12-14 (locked, charging, volume 0, media only): baseline-2, 5 replies, median 8.9 s; primer, 10 replies, median 2778 ms, worst 2906 ms; silent track, 10, median 2754 ms, worst 3203 ms; prime first sentence, 10, median 2795 ms, worst 3036 ms; 3 to 8 underruns in every reply.
- T-237's device gap run: not run.
- Speaker against Bluetooth: never measured.

## Device recipe (not run, needs a device session)

1. Deploy the plugin first (its intake takes the new fields; an app on an old plugin falls back to the T-214 shape and loses them), then install this build.
2. Locked, Direct mode, Otto: one call over Bluetooth and one on the speaker, about 10 turns each, including one long reply and one "Radio, that felt off" during a wait.
3. On bjslab: `plugin/feedback-report.py --since <the session's day, YYYY-MM-DD>`. Read the `route=…, locked=…` lines (n, median, p90, worst, stalled, misses) and the felt-off line, which should name its turn and that turn's wait.
4. Commit counts and outcomes only.
