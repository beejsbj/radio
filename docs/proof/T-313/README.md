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
  stop. The proposed replacement must have no effect. A bare stop or an overlapping yes can do neither.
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
  Test “no wait, cancel”, “no wait, stop” and “wait no, don’t” outside
  playback while work is running. Expect no new turn, card answer or email effect on cancellation.
  “Scratch that, Otto”, “cancel that, thanks” and “forget it, never mind” must
  stop one job without starting a new one. The local transcript keeps the proposed words.
  Start “thank Sam” and a timer. “Cancel that, thank you” must leave both alone.
  Reverse the jobs and check “cancel that, email Alex instead, thank you” keeps
  its last two words without selecting a newer job containing “thank”.
  “No wait, stop, thank you” over a pending approval must only silence playback.
- On `9c903052`, “Otto, no wait, stop” and “Otto, wait no, stop, thank you” over
  a route explanation both stopped the unrelated timer. In `AmbiguousPlaybackStopTest`
  check that playback cuts, both jobs finish and nothing else starts. Split the stop
  before and after the interruption verdict. An explicit change to the older email
  must still stop only that job.
- `AmbiguousCorrectionTest` checks ordinary questions, conflicting job names and
  one specific email correction. Changing a timer for Alex cannot select an
  email to Alex. Setting a reminder cannot select a timer on “set” alone. Count the actual stop IDs, new sends and effects.
  `AmbiguousAdmissionTest` checks approval and free-text cards plus a job ending
  before the verdict or the name claim. Require a spoken clarification and a fresh
  answer after the card plays again. A bare cancellation cannot select the survivor.
- On `e6feef2b` six of seven job-choice probes stopped the wrong job or stopped
  one without a clear request. Four card and delayed-admission probes failed too.
  “Stop the email” became “the email”. With a timer for the same recipient,
  “no wait, stop the email to Sam” stopped the timer. Test both against a route
  reply. Count one email stop and no new send or reuse offer. Two identical
  emails need clarification. “Wait, email Alex instead” over an approval used
  to start a second job. Require one stop and no second send.
- On `37a015d1`, interrupt Otto’s spoken email result at 6 s with
  “Otto, no wait, email Lee instead”. Both interruption settings sent
  another email. With Taylor’s invoice also pending, the change stopped
  that job. In `AmbiguousPlaybackStopTest`, check that playback really
  started and was cut, the report acted once and no job received a stop.
  The unrelated invoice must still act once. Repeat after switching to
  Rose, with Otto’s result beginning during the named correction.
  Also restore the volume at 20.5 s, complete the original silently
  before recognition at 22.5 s, then cut the reply. Count no new send.
  With two reminders and an unresolved reference, require a spoken
  clarification, both original effects and no stop.
- On `e76f2318`, let the original email take effect and finish without
  a spoken result during the 3,700 ms interruption decision. Verify that
  completion arrives between the spoken change and the cut. Require
  one original effect, no new send, no stop and no card answer. Repeat
  with the change split across two stretches and with a second email.
  Without playback, repeat with the email ending while the caller is
  speaking and during the pause before the change is sent for a decision.
  A silent success needs one explicit report of what remains unknown.
  With a spoken result, require it to start on time. Keep both identities
  through the overlapping speech and ask again instead of stopping either.
- On `e76f2318`, “send the report to Alex instead” could stop “send the
  report on taxes to Sam”. In `AmbiguousCorrectionTest`, require no stop
  and one original effect. With both the plain and tax reports running,
  require only the plain job's stop ID and only the tax report's effect.
  Repeat across a delayed interruption in `AmbiguousPlaybackStopTest`.
- On `72af4865`, “make the report for 2027 instead” stopped a plain
  report, even with an unrelated timer running. Run `AmbiguousCorrectionTest`
  and `AmbiguousPlaybackStopTest`. Require zero stops for the plain report
  and exactly one effect for each original. With the annual report and
  plain report running together, require only the annual report’s stop ID
  and only the plain report’s effect. Repeat across the delayed interruption.
- Also on `72af4865`, “yes when you’re ready” and “yes, why not?” started
  new work after cancellation. In `OtherBotApprovalTest`, require zero new
  sends, card answers or effects. Try a condition after a restart and on a
  locked start. A fresh request asking the time still goes through. Adding
  “go ahead” after the time question must keep the whole line local.
- On `6aae0c0a`, “use Alex for the report on taxes instead” stopped a job
  for “the report”. With both running it stopped the wrong one. In
  `AmbiguousCorrectionTest` and `AmbiguousPlaybackStopTest`, require no
  stop and one effect for the plain report alone. With both, require a stop
  for the tax report only. Check the run ID, effects and absence of a new
  send in quiet and over playback, including a split at “no wait” with
  a 3.7 s verdict delay. Two identical titles require clarification.
  Repeat with different recipients, message subjects and a longer title.
- Also on `6aae0c0a`, a change naming Sam stopped Taylor’s email while a
  timer ran. Require both effects and no stop. On that same revision,
  “Otto, yes absolutely” after cancellation started a new job. In
  `OtherBotApprovalTest`, require zero extra sends, card answers and
  effects. Include a locked start, a restart and both name positions.
  “Otto, yes, what time is it?” and “Hey Otto yes what time is it” should
  each send one fresh question. Without a pause or greeting before
  “yes”, the local addressing rules can still withhold the line.
- In `InterveningReplyTest`, read Rose’s approval and let Otto ask about
  invoices. Both yes and no previously answered Rose. Require a new
  reading before a fresh answer can apply. A quoted outcome must disarm
  the earlier reading too. The fixed stop notices alone leave it intact.
- On `43324351`, changing a Thursday dentist appointment lookup to Friday
  stopped the rent lookup that ended in “Friday”. In `AmbiguousCorrectionTest`
  and `AmbiguousPlaybackStopTest`, require the appointment’s stop ID and only
  the rent effect. Repeat across a 3.7 s interruption delay. With only rent
  running, or two possible appointments, require clarification and no stop.
  Also compare two types of payment, two pickups and an extra qualifier.
- Also on `43324351`, “tell me why Sam chose to instead take the train”
  stopped a request to tell Lee about a train. Require clarification and
  only the original effect. Repeat the question controls with ？ and ؟,
  including a fullwidth question mark after a playback stop.
- In `OtherBotApprovalTest`, cancel the email after the approval reading,
  then say “Otto, yes”. The old engine sent a second turn and its effect ran.
  Count one stop, no card answers, no second send and no effect. Repeat with
  a denial, a trailing name, a locked start and a backend restart. A separate
  question starting with “yes” must still reach Otto. Keep the fresh Rose
  approval and denial controls.
- On `66266a50`, changing a dentist reminder stopped rent. “Set the timer
  for five minutes instead” ran both timers. In `AmbiguousCorrectionTest`
  and `AmbiguousPlaybackStopTest`, compare matching, different and duplicate
  subjects and a timer with only a duration. Count effects independently of
  speech. Require the single matching stop ID and no new work. Repeat over
  playback with a second job and a 3.7 s delay.
  In `CorrectionAdmissionTest`, after both originals settle, start the new
  email. Repeat “set a timer for fifteen instead” while only that email runs.
  Expect a clarification. A fresh timer request without “instead” can
  proceed. Correcting the email must still leave the new timer alone.
- On the same revision a reuse question ran the saved email. A reset
  question let a later request through despite an unknown stop. In
  `CarryCorrectionTest`, ask after the offer plays through, then repeat
  with a question in either half of a split instruction. Require no new
  send, effect or card answer. In `CorrectionRecoveryTest`, ask about
  starting fresh after the warning. A later named request must still wait.
  Run the existing affirmative controls alongside both.
- On `6a2f60d6`, “Otto, email Alex instead of Sam” started another job.
  Repeat the recipient checks without “no wait”, in quiet and over playback.
  Give an unexpected send its own effect after 500 ms. Assert it never runs.
  Check a mismatch after “hold on”, the right stop after a speech stop and
  a split correction with a 3.7 s interruption decision. A question, an
  incomplete match or two jobs for Sam must leave the originals alone.
  After “no wait”, “Otto, email Alex” gets a clarification at 750 ms and
  starts a separate request at 2.5 s. At the same 2.5 s gap “Otto, email
  Alex instead” makes its own change. Require one targeted stop and no
  replacement effect until a fresh instruction.
- On `6a2f60d6`, “actually email Alex the invoice instead” stopped Taylor’s
  report. With two jobs for Sam it missed his invoice. In `AmbiguousCorrectionTest`
  and `AmbiguousPlaybackStopTest`, compare mismatches, duplicate invoices and
  a single matching document. Check the stop ID and each original effect.
  Repeat across a pause over a reply. In `PlayingMixedClaimTimelineTest`,
  interrupt the reading of the report approval. A conflicting document must
  get a clarification, no stop, no new send and no card answer.
- On `fe9335e4`, “stop, stop sending the email to Sam” bypassed the job
  check. Run both cancellation suites below with and without playback.
  With Taylor’s job alone, expect local clarification and one original
  effect. With jobs for Sam and Taylor, stop only Sam’s job and count
  only Taylor’s effect. Test a third stop without commas, a late verdict,
  a question, a negation and the speech-only “stop stop talking”.
- On `b26e962c`, “cancel that email to Sam instead” stopped Taylor’s email.
  During playback, “stop sending the email to Sam” reached the bot without
  “stop”. In `AmbiguousCorrectionTest` and `AmbiguousPlaybackStopTest`,
  check the request sent to Taylor alone and with a second job. Require
  local clarification, no new turn, no card answer and one original effect
  per job. With one email to Sam and one to Taylor, require only Sam’s stop
  ID and Taylor’s effect. Keep the separate “cancel that, email Alex instead”
  replacement control. Repeat the interruption with a 3.7 s verdict delay.
- On `32d52ce0`, “Otto, no wait, email Alex instead of Sam” stopped an
  email to Taylor. In `AmbiguousCorrectionTest`, run Taylor’s job alone
  and alongside Sam’s. Require Taylor’s effect in both cases and a stop
  only for Sam. Check a missing, partial or duplicated recipient. In
  `AmbiguousPlaybackStopTest`, repeat the mismatch over a route reply
  with and without a pause. Playback cuts and both original effects run.
- On `32d52ce0`, a refusal naming Alex’s invoice stopped Sam’s report.
  Try both quiet speech and an interruption. Repeat the original in the
  refusal, then try “don’t email Sam, use Lee instead”. The short form
  needs one matching recipient. Two emails to Sam require clarification.
  With just the email running, “cancel the timer” used to start a new
  turn. Count sends as well as stop IDs and effects. With a timer
  running, “no, stop the timer” must not offer to reuse a change. After
  timer creation ends, the ordinary cancellation still reaches the bot.
- On `ccc27d44` a timer to email Sam could be stopped as an email.
  In `AmbiguousCorrectionTest`, try stopping, cancelling and changing
  the email. Check zero stop IDs and one timer effect. Add an actual
  email and require its ID alone to be stopped. Reverse the nouns and
  check a message about a timer. A recipient mentioned only in the
  message must not identify the email.
- “Shred the report instead” must not stop an email about the report.
  Queue it behind an email correction that is still awaiting admission.
  Once the first change is admitted, require the second-change warning
  instead of a new job. Count only the stop for the first change.
- On the same revision, after timer creation completed, both “stop the
  timer” and “cancel that timer” disappeared. In `CorrectionWorkTimelineTest`,
  check each command reaches the bot once through push-to-talk, appears in
  the transcript and has one fake effect. No run gets a stop by ID.
  The intervening “scratch that” must stay local.
- On `ccc27d44`, “stop the email” also stopped an address lookup.
  Over a route reply, “no wait, email Alex instead?” stopped a job.
  In `AmbiguousPlaybackStopTest`, try one stretch and a split question.
  Expect the route audio to stop and a clarification to play. Both
  original effects must run and no replacement can start.
- In `CorrectionRecoveryTest`, lose both the original start and finish.
  After the warning and explicit reset, a new timer approval went
  unread on `ccc27d44`. Check it before and after its own start event.
  Keep the old and unidentified cards silent. Require a fresh reading,
  one timer effect with a fresh eligible yes and none on a locked start.
- On `91ea7d36`, “Otto, don’t stop the email” stopped the email. “Do not
  cancel the timer” stopped a second job. Check both original effects and
  zero stop IDs, new sends or answers in the three `Ambiguous` suites.
  Contrast “Otto, stop the email”. Split the refusal after “don’t” over
  playback with a fast and a delayed interruption verdict. Include a turn
  model that calls that first stretch complete. Replace the second half with
  an aside and check the transcript and backend. A pending approval still
  needs its own fresh reading and answer.
- With a timer running, try “change that email to Alex” and “cancel that
  email”. On `91ea7d36` both stopped the timer. Include a timer for Alex and
  a matching email as controls. A named cancellation has no reuse offer.
  In `PlayingMixedClaimTimelineTest`, start a verified change 450 ms after
  “no wait” ends. Stop at once used to lose the change before the first
  transcript arrived. Check the same stop ID and zero email effects with
  both interruption settings. Another voice must leave the email alone.
  Check the “make it fifteen” control in `AsideBoundaryTest`. Keep a single
  timer eligible and a single email unchanged. Ordinary “cancel the parcel”
  still needs normal admission and the original name-claim deadline.
- `RunEventsTest` decodes a recorded synthetic stream and a completion before
  start. Check the client ID, reject a different bot and read the original result.
  Only the unrelated timer card can take a fresh answer. A late start cannot
  issue a stop. Check a conflicting completion before the surviving job’s reply.
- In the delayed ID cases, start the email before the timer.
  Delay the email’s run ID until after the timer asks, including past the stop timeout.
  Whether start or completion identifies the job, only the unrelated, still-open timer
  can take a fresh answer. Count the timer effect for the backend-generated approval.
- `CorrectionAdmissionTest` exercises stale answers during a change and a fresh reading
  after rejection. `SpokenAnswersTest` checks both card types and their run IDs.
  A locked start must never authorize a spoken answer. If a run finishes while a
  correction waits for a name, a claimed cancellation reports the end without sending
  anything. A claimed change asks for a fresh named request. Never replay the old result.
  Check a silent finish, a reply cut short and playback finishing without a start.
  Each must leave the effects explicitly uncertain.
- Compare success during admission with a final message at 5.30 s, just before
  either the 5.31 s already-finished response or the 5.32 s completion. Require
  one labelled original result or an uncertainty warning for a long or absent
  result. Check the fake effects separately from what the bot says.
- `UnenrolledCorrectionTest` and `OtherBotApprovalTest` put Otto’s email and
  Rose’s timer on the same call. Without enrolment, an interruption naming
  Otto must stop only his email, even across a pause. After a full reading
  on an eligible call, yes or no still answers Rose’s timer once. A locked
  start permits neither. On `e88d6fb7` three cases stopped the timer and
  two swallowed a valid answer. The locked control held.
- `StopOutcomeTest` checks the runtime result. Require all five adapter cases in
  `test_correction_stop_hermes.py` to run. A signal cannot undo a completed effect.
  Count a tool that commits after the signal before both success and cancellation.
  On the call timeline the signal at 5.35 s, the effect at 8.25 s and the
  matching end at 9.27 s must leave only the original request at the backend.
  Check replay, mismatched IDs and a missing end. After the timeout, only a
  matching already-finished response or stream end proves that the run ended.
- `EffectUncertaintyTest` counts fake effects after a silent success, a failure,
  an interruption, a cancellation and an already-finished response. On
  `e88d6fb7` all five produced a second effect. A late yes reached the bot in
  a sixth test. A restart with no completion stayed closed. Require no automatic
  second send even when a completion is replayed. Check a cut or unheard report,
  a bare name, a stale approval and a fresh named request after the warning.
- `ShiftClaimTest` covers a speaker change while a job runs. On `31625f7f`,
  a bare name at 9 s sent the caller’s earlier aside after another speaker
  intervened. Check the 9 s and 23 s returns, an unverified voice with a slow
  verdict, the original answer, the fake tool, transcript, reconnect and Feel.
  A single uninterrupted line still reaches the tool once.
- On `31625f7f`, `AddressedCorrectionTest` stopped the newer timer instead of
  the email and dropped a fresh list question after “Otto, stop” over Rose’s reply.
  Check the stop ID, both tools and the exact delivered words. Neither a bare
  name nor “yes” after the stop can send a request.
- The first four carry probes failed on that head. The local phrase reached the bot
  as new work. `CarryCorrectionTest` now requires the corrected words exactly once
  after the report finishes and a verified named instruction. Count the actual
  fake approval, denial and effect with a stale yes, a mumble and a locked start.
  On `9c903052` a 700 ms pause after “Otto, I checked” lost the change. In one
  verified turn expect a single effect. A completed half or an intervening voice
  must never release it. Check expiry, replay, a new card, End, a cut and a restart.
- Five recovery probes on the same head received only the original request by
  75 s. `CorrectionRecoveryTest` checks a restart, no start, unknown stop, no
  answer and no completion. Require a full warning, feedback on a refused retry,
  a local named reset and a fresh question. Count just one old effect and one clock lookup. Check a
  delayed start and an unheard warning separately.

[Earlier red runs and mutation evidence](https://github.com/beejsbj/radio/tree/f9629ede84adf9e4ce588c74c445fbcf3255d61f/docs/proof/T-313)
apply to that revision. Synthetic results cannot establish a real locked Bluetooth call.
