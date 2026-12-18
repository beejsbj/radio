# T-313 · Correcting a request during a Direct call

Run the synthetic suites from the repository root with the Android SDK and Hermes Agent available.

```sh
cockpit resources run --profile local-small --wait 5400 -- env COCKPIT_RADIO_CONFIG=/nonexistent app/build.sh --continue :call:test :app:testDebugUnitTest :speech:testDebugUnitTest
cockpit resources run --profile local-small --wait 5400 -- plugin/test.sh -rs
```

- `PlayingMixedClaimTimelineTest` separates two complete turns during playback, even when
  the interruption verdict is delayed. A bare name cannot authorize both. The named
  “stop, don’t” control keeps its negation through the next stretch and “send now”.
  With “no wait” on either side of the name, check that only the original job gets a
  stop before one replacement effect. A bare stop or an overlapping yes can do neither.
  Split just after “no wait”. Check the interruption decision before, during and after
  the addressed continuation. A late or unrelated request must not inherit the stop.
- `CorrectionTimelineTest` checks the interruption boundary and the separate addressing
  decision. `CorrectionRoutesTest` uses fake Bluetooth SCO and speaker routes.
  Check the warning under Talking over a reply in the synthetic Feel renders.
- `CorrectionRulesTest` and `CorrectionWorkTimelineTest` check which job changes, including
  switches, retries, stale replies and replay. Stopping playback alone leaves work running.
  Outside playback, release push-to-talk or finish a hands-free turn on “no wait” or
  “wait no”. The email and a later timer should each run once. Compare an unfinished
  pause with a real continuation. Over an approval, retain “no” in “wait, no more email”.
  Compare “never mind” with “never mind that” over an approval, alone and with a
  replacement. Keep every word of “email Alex, I don’t want Sam” after “never mind
  that”. A bot name after a pause must not select a job.
  Test “no wait, cancel”, “no wait, stop” and “wait no, don’t” while
  work is running. Expect no new turn, card answer or email effect on cancellation.
  “Scratch that, Otto”, “cancel that, thanks” and “forget it, never mind” must
  stop one job without starting a new one. A real replacement keeps its words.
  Start “thank Sam” and a timer. “Cancel that, thank you” stops only the timer.
  Reverse the jobs and check “cancel that, email Alex instead, thank you” keeps
  its last two words without selecting a newer job containing “thank”.
  Check “no wait, stop, thank you” during playback over a pending approval.
  Delay the email’s run ID until after the timer asks, including past the stop timeout.
  Whether start or completion identifies the job, only the unrelated, still-open timer
  can take a fresh answer. Count the timer effect for the backend-generated approval.
- `CorrectionAdmissionTest` exercises stale answers during a change and a fresh reading
  after rejection. `SpokenAnswersTest` checks both card types and their run IDs.
  A locked start must never authorize a spoken answer. If a run finishes while a
  correction waits for a name, a claimed cancellation reports the end without sending
  anything. A claimed replacement goes once. Never replay the old result.
  Check a silent finish, a reply cut short and playback finishing without a start.
  Each must leave the effects explicitly uncertain.
- Compare success during admission with a final message at 5.30 s, just before
  either the 5.31 s already-finished response or the 5.32 s completion. Require
  one labelled original result or an uncertainty warning for a long or absent
  result. Check the fake effects separately from what the bot says.
- `StopOutcomeTest` checks the runtime result. Require all five adapter cases in
  `test_correction_stop_hermes.py` to run. A signal cannot undo a completed effect.
  Count a tool that commits after the signal before both success and cancellation.
  On the call timeline the signal at 5.35 s must not release the second job. The
  first effect lands at 8.25 s. Only the matching end at 9.27 s releases one
  replacement. Check the original result, replay, mismatched IDs and a missing end.
  Let the replacement answer while the signal warning still plays. Check the
  caller hears the original failure or cancellation before the new answer,
  with one replacement effect and unchanged send times.
  Separately, withhold the stream end until 29.27 s. After the warning at 8.25 s,
  only the matching already-finished reply at 9 s may release the change. A repeat
  at 9.2 s and the stream end cannot send it again. Confirm the next request works.

[Earlier red runs and mutation evidence](https://github.com/beejsbj/radio/tree/f9629ede84adf9e4ce588c74c445fbcf3255d61f/docs/proof/T-313)
apply to that revision. Synthetic results cannot establish a real locked Bluetooth call.
