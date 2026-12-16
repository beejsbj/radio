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

[Current synthetic Direct settings](https://github.com/beejsbj/radio/blob/0c4765d6e31a1a2f4716c5632619791f42bf62d9/docs/proof/T-350/strict.png)
show the strict pair, the Fast cutoff and the Live timeout warning. The render uses
synthetic settings at 400 dp, 1× text in light mode. Fast is disabled under **Always ask**.

On [`fa081414`](https://github.com/beejsbj/radio/commit/fa0814146b8018abebabcfa5aa8be284b6b5dde6), all 46 checks passed
without skips. Run from the repository root on the approved Gradle runner.

```sh
app/build.sh --continue :app:testDebugUnitTest --tests '*FeelAdmissionTest' --tests '*LargeTextTest' \
  --tests '*FeelLayoutTest' --tests '*FeelScreenTest' --tests '*FeelSurfacesScreenshotTest.strictAdmission'
```

The selection covers 18 admission, 11 large-text, six layout and ten settings screen
checks, plus the synthetic render at `app/app/build/screenshots/T-292/strict-1x-light.png`.
At 360 × 640 dp and 2×, `fastRiskIsInViewBeforeItsEnabledButtonAtDoubleText` scrolls
to the enabled Fast button. The cutoff, completed actions and history warning must
all be visible above it.

To reproduce the two failures, start with [`54cf573f`](https://github.com/beejsbj/radio/commit/54cf573fdd169a3a57cd25863291ac0a20cc1694)
and copy only the following two methods from [`FeelAdmissionTest.kt` on `fa081414`](https://github.com/beejsbj/radio/blob/fa0814146b8018abebabcfa5aa8be284b6b5dde6/app/app/src/test/java/dev/burooj/cockpitradio/ui/FeelAdmissionTest.kt).
Leave the existing assertion about Live wording unchanged. With this test-only change,
`app/build.sh --continue :app:testDebugUnitTest --tests '*FeelAdmissionTest'` failed
two of 18 checks.

* `fastExplainsWhenARejectionCanNoLongerStopWork` lacked the four-second and End
  warning. It checks the text before and after Fast is selected.
* `liveWarnsAboutTheFirstMissEvenWithStrictDirectSaved` lacked the risk of a first
  missed verdict. It saves **Always ask**, switches to Live and Auto, and checks
  the warning and saved pair.

These checks prove what the screen says. No physical voice, live provider or locked
Bluetooth call was used. This screen proof predates the separate #48 fixes for
delayed recognition near the claim deadline and older unsent speech after Stop.

## Earlier regression controls

The [previous warning checks](https://github.com/beejsbj/radio/blob/54cf573fdd169a3a57cd25863291ac0a20cc1694/docs/proof/T-350/README.md#current-guard-and-warning-checks)
caught a missing first-wait warning and 704 px of offscreen Fast help. All 44 passed
on `0fc77621`. For the [single and overlapping claim checks](../T-312/README.md#direct-admission-after-the-mixed-turn-replay),
use `:call:test --tests '*MixedClaimTimelineTest' --tests '*DirectAdmissionBoundaryTest'`.

The Direct fallback tests failed five of 21 checks on the prior wording and engine.
A name could reach the bot without the held line, the delayed verdict could send
both separately, and a Live refusal could activate Fast. The checks also cover the
call-start snapshot, locked approval rules, held speech, the saved feedback fields
and a genuine Direct start. All 141 passed on `5a1bd202`.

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

[Earlier switch and mutation checks](https://github.com/beejsbj/radio/blob/54cf573fdd169a3a57cd25863291ac0a20cc1694/docs/proof/T-350/README.md#earlier-results-on-b2c28dd5)
record the original controls and the effects of disabling each one.
