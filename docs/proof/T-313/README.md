# T-313: correct Otto mid-reply without losing the first word or approving the old request

Synthetic bots, timelines and fakes only: no phone, no real voice, nothing billed. Design and its provisional calls: `docs/dev.md`, "Corrections (T-313)", and the notes on T-313.

## Criteria and evidence

| Criterion | Evidence |
| --- | --- |
| 1. Early overlapping speech keeps the correction's first word, ducks promptly and cuts the obsolete reply; "mm-hm", echo and other speakers leave the request alone | `CorrectionTimelineTest` (8): "stop, don't" + "send that email" sends "don't send that email"; enrolled, "don't do that, use the other one" ducks at once and is sent whole; "mm-hm" in his voice, another voice, and the reply's echo cut nothing. Red first: `red-criterion-1.txt`, 3 of 8 failed (the 5 that passed are guards) |
| 2. Stopping speech vs changing work: only the matching request; one running job, a second unrelated job, late audio or results; no global stop, no lost task, no second start, no stale playback | `CorrectionWorkTimelineTest`: a correction stops only its job, by its id, and its replacement goes once; a new request while a job runs stops nothing; correcting Otto's job leaves Rose's running; late words from a stopped job never play; "scratch that" stops and sends nothing. `CorrectionRulesTest`: which request a line corrects |
| 3. A fake pending approval replaced before its answer: a late yes authorises neither version; a fresh clear yes applies once, a mumble asks again, no denies; a locked-start call never approves by voice | `CorrectionWorkTimelineTest`: in red, the late yes approved the replaced card (`a_t_1`); now it approves neither and reaches no bot, and a fresh yes approves the new card once; mumble then no; locked start |
| 4. Through the plugin: a successful stop, an already completed change, an unknown outcome; say what happened with no claim of reversal; nothing conflicting while uncertain; the effect counted apart from speech | `plugin/cockpit/tests/test_correction_stop_hermes.py` (3, real Hermes Agent adapter base class, a stand-in run with a synthetic effect counter): stopping (no effect), already_finished (one effect, unchanged), 503 stop_unavailable (the run goes on, one effect); one run, nothing queued, no `/stop`. `StopOutcomeTest`: the route's answers become the engine's outcome, anything else Unknown. `CorrectionWorkTimelineTest`: what is said for each, the replacement held while the outcome is unknown, and the scripted backend's own effect count |

Red for criteria 2 to 4: `red-criteria-2-4.txt`, 14 of the 18 new call tests failed (the 4 that passed are guards). The plugin tests pin T-301's route and so had no red phase; a mutation of the route fails them (`mutations.txt`).

## Mutations

`mutations.txt`: 13 of 13 caught in the app and call engine, plus one in the plugin.

## Suites

At `78d0f210`, Mac lane: `:call:test` 497 tests, 0 failures; `:app:testDebugUnitTest` 1303 tests, 0 failures (one lock); `plugin/test.sh` 685 passed, 1 skipped.

## Not run

- **Device proofs on the speaker and over Bluetooth** (criterion 1's routes): not run; for the device runner, after 2 am. The timelines use synthetic timings; how promptly the duck lands and how echo behaves on each route are unmeasured on the S23+.
- **Live Hermes Agent turns:** the plugin tests drive the real adapter base class with a stand-in run, not a model; nothing billed.
- **Main not merged yet** (#56 first, by the orchestrator's order): `HandsFreeTurns` overlaps with #56's items 2 and 3 and will be reconciled then.
