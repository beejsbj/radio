# Choosing admission in Feel (T-350)

For T-314, first confirm the backend judge is off. Feel does not turn it on or off.
Enrol your voice and select **Hands-free** and **Direct**. Under **Lines that name no bot**,
choose **Wait for the judge** and **Always ask**. Enable **Spoken cues** to hear
“Who was that for?” The hold works silently too.

With the gate open, start a request with “Otto, …” to send it directly.
Otherwise say “Otto” or “for Otto” within 10 seconds of the hold to send the held words.
In Direct, only a single held turn can be sent this way. If several overlap, give a fresh
request with the bot’s name. A bare name cannot select one of those turns, even after partial expiry.
A new, fully addressed request also clears a single aside.
A call started locked never approves by voice.

## Safety and integration

Only the pair above keeps the first unnamed line out of the bot even when idle and the first
judge request fails. This is a bot admission rule. The app sends the transcript to the backend
on the first addressing request. With the chain off, the backend returns `no_judge` before
bot or provider work, and the app remembers that answer for this call.
Without a usable voice print there is no own-voice gate. Push-to-talk uses the Talk press.
The old defaults remain **Wait for the judge** and **Send without asking**.

Feel shows the two choices in **Direct** and **Auto**. Auto can start directly if it cannot
get a Live credential. That uses both saved choices, including **Send at once** if selected.

With a voice print, **Live** waits up to four seconds for the judge. Live uses
**Send without asking** regardless of the saved Direct choice. The live voice can receive
the first unnamed line if the judge is off, the connection fails or the first verdict
times out, even with **Always ask** saved. On fallback, an unanswered Live turn can go
to the bot. Choosing Direct from the start avoids this path.

After switching from Live, Direct waits for the judge and uses the saved judge-off choice,
even when explicitly selected Live was refused immediately. Feedback records the saved
settings, so a saved `fast` can accompany a fallback call that waited for the judge.

In Direct, **Wait for the judge** can still release a first unnamed line on connection
failure, a four-second timeout or End while waiting. This applies with **Send without asking**
or **Ask while busy** when idle, including after fallback. Work can outlive the call.
With an enrolled voice and **Always ask**, that first miss, timeout or End keeps a new
unnamed Direct line out of the bot.

The service takes the snapshot at call start. A change during voice lookup applies next time.
Push-to-talk hides the controls. A later hands-free start, including a hands-free override,
uses the saved choices. Feel does not report whether the backend judge is available.

* **Send at once** requires **Send without asking**. The first unnamed line can start work
  before a verdict, even with the judge off. If the judge rejects a watched line in time,
  Radio removes it from the call screen and requests a stop. After a four-second timeout
  or End while waiting, a late rejection triggers no stop. Unfinished work can continue.
  Take-back cannot undo completed actions. Accepted lines can stay in Radio history.
* **Send without asking** admits asides while the gate is open and the judge is off.
* **Ask while busy** needs a name if the call is waiting for a reply or playing one at any point
  from the first words through the Direct decision. An interruption or delayed verdict
  cannot make those words idle. An idle aside can still go through, including on an initial failure.

PR #48 supplies admission. PR #59 controls how long the gate stays open.
When integrating both, keep the conversation gate for this exercise. A per-turn gate
can discard a line instead of holding it for a name.

## Reproducing the checks

Run from the repository root on the approved Gradle runner.

```sh
app/build.sh --continue :call:test --tests '*DirectFeelScopeTimelineTest' --tests '*BusyAdmissionTimelineTest' \
  --tests '*LiveDirectSplitTimelineTest' --tests '*AsideTimelineTest' --tests '*AsidesTimelineTest' \
  :app:testDebugUnitTest --tests '*FeelAdmissionTest' --tests '*FeelLayoutTest' --tests '*FeelScreenTest' \
  --tests '*CallRuntimeWiringTest' --tests '*CallServiceCallAudioTest.servicePasses*' \
  --tests '*FeelSurfacesScreenshotTest.strictAdmission' --tests '*LargeTextTest'
```

The command above reproduces the earlier 141 checks on `5a1bd202`. For the 123 checks
on `f8802418` (88 call, 35 app), omit only the
`*LiveDirectSplitTimelineTest` and `*LargeTextTest` selectors.

* The Compose tests tap each choice, reopen the store and verify what the engine sends or holds.
  They also check the feedback keys, the 10-second expiry and the handling of conflicting saved choices.
* The service test delays a fake voice lookup, changes Feel and inspects the runtime at the start
  boundary. It must receive the original strict snapshot. No models or network start.
* The separate locked runtime test passes saved settings directly to a harness with synthetic voice
  checks, a fake audio front and a backend with no judge. It checks zero bot turns before a name,
  one after a verified name, and phone-only approval. It does not check backend transcript privacy.
* The call timelines use a scripted live voice and Direct bot. They check pending audio, playback,
  delayed recognition and verdicts, interruptions, fallback, End, named requests and idle speech.
* The strict synthetic render writes `app/app/build/screenshots/T-292/strict-1x-light.png`.
  It shows the disabled Fast option. The enabled control has its own 2× check below.

## Guard and warning checks

Run the UI checks on the approved Gradle runner.

```sh
app/build.sh --continue :app:testDebugUnitTest --tests '*FeelAdmissionTest' --tests '*LargeTextTest' \
  --tests '*FeelLayoutTest' --tests '*FeelScreenTest' --tests '*FeelSurfacesScreenshotTest.strictAdmission'
```

* `fastExplainsWhenARejectionCanNoLongerStopWork` checks the enabled Fast option before
  and after selection. A timely rejection requests a stop. A rejection after timeout or End
  cannot stop the work. `fastRiskIsInViewBeforeItsEnabledButtonAtDoubleText` scrolls to
  that button at 360 × 640 dp and 2× text. The cutoff, completed actions and history
  warning must all fit above the button.
* `liveWarnsAboutTheFirstMissEvenWithStrictDirectSaved` saves **Always ask**, then selects
  Live and Auto. Both must explain the first timeout or connection failure and the risk
  of replay on fallback. The settings must still be **Wait for the judge** and **Always ask**.
* To check sensitivity, run the two new admission tests against the wording in
  [`54cf573f`](https://github.com/beejsbj/radio/commit/54cf573fdd169a3a57cd25863291ac0a20cc1694).
  The missing cutoff and Live warnings should fail separately. The
  [earlier strict render](https://github.com/beejsbj/radio/blob/f077b6d51c63b51078989813ea573720cad79ef2/docs/proof/T-350/strict.png)
  predates these changes.
* Earlier, two of 27 checks failed when the first-wait warning was missing and the entire
  704 px Fast warning was offscreen. At `0fc77621`, 44 checks passed without skips.
  The single-hold and overlap controls also run under `:call:test --tests '*MixedClaimTimelineTest' --tests '*DirectAdmissionBoundaryTest'`.
  See [the guard proof](../T-312/README.md#direct-admission-after-the-mixed-turn-replay).

## Earlier Direct scope review

Adding the five regressions to `f8802418` failed five of 21 checks. One timeline sent only
“Otto” and the delayed verdict sent the request and “Otto” separately. The other failures
caught an immediate send after refusal and missing warnings. On `5a1bd202`, all 141 focused
checks passed (94 call, 47 app, no skips), including both timelines and the 2× layout.

The engine uses the actual start mode. A saved Fast choice cannot take effect during fallback,
including on the tick that switches mode, or when a later cue change restores the saved settings.
`DirectFeelScopeTimelineTest` checks a name after a failed Live verdict and a name queued behind
that verdict. Each sends just the held request once. `LiveDirectSplitTimelineTest` keeps the
Direct take-back control and requires zero dispatch for a rejected line after a Live refusal.
`BusyAdmissionTimelineTest` checks the Live wait and follows speech into Direct when a verdict
arrives after playback. No Direct name requirement applies to speech settled entirely in Live.
`FeelAdmissionTest` checks the warning before selection, the hidden controls in Live and the two
startup outcomes. The call-start snapshot still records the saved choices.

## Earlier results on b2c28dd5

Daytona ran the eight new cases against the pre-change app from #48.
All eight failed. The controls were absent, a saved name requirement reopened as Open,
and the locked runtime sent the unnamed line to the fake backend.
With the change, all 46 focused tests passed, including the 1× and 1.3× layout checks.

Each switch-off below ran the eight new cases with a single change in the disposable sandbox.
The source was restored between runs.

| Change | Tests that failed | Example |
| --- | ---: | --- |
| Force Open in call settings | 6 | The locked runtime sent before a name. |
| Force NameWhileBusy | 5 | Reopening Open recorded the busy setting instead. |
| Force Isolated | 2 | Choosing Fast recorded Isolated. |
| Force Fast | 7 | The first unnamed line went before a verdict. |
| Enable incompatible buttons | 3 | Fast remained available alongside Always ask. |
| Skip the judge-off preference write | 3 | Always ask reopened as Open. |
| Disable release by name | 2 | The backend received the name instead of the held request. |

After restoration, `app/build.sh --continue :call:test :app:testDebugUnitTest :speech:testDebugUnitTest`
is the equivalent project command. The Daytona run used Gradle with a temporary mirror of the
pinned Kotlin DSL plugin and a larger build heap. All 1,344 app, 592 call and 32 speech tests passed
with no skips. [The earlier synthetic Feel screen](https://github.com/beejsbj/radio/blob/a79965996cb2cee782ef04e8a325eed4c55aeb8d/docs/proof/T-350/strict.png) shows the strict selection.
