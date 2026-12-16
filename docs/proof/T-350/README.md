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

A call that starts in Live keeps **Wait for the judge** through a switch to Direct, even
when explicitly chosen Live is refused immediately. This protects a pending name prompt and
queued verdicts. The saved judge-off choice applies as soon as Direct begins. While still in
Live, the judge-off rule is **Send without asking**, so the live voice can hear unnamed speech.
Already admitted, unanswered Live turns can reach the bot on fallback. Choose Direct to apply
the strict pair from the start. Feedback records the saved pair. A saved `fast` value can
therefore accompany a fallback call that waited for the judge.

**Wait for the judge** can still send the first unnamed line before the call knows whether
the judge is on. With **Send without asking**, or **Ask while busy** when idle, a connection
failure, a four-second timeout or pressing End before the first answer can release that line.
This also applies after fallback. Work can outlive the call. **Always ask** with the wait
keeps an unnamed line out of the bot on that first failure, timeout or End when the
own-voice gate is in use. This still requires an enrolled voice.

The service takes the snapshot at call start. A change during voice lookup applies next time.
Push-to-talk hides the controls. A later hands-free start, including a hands-free override,
uses the saved choices. Feel does not report whether the backend judge is available.

* **Send at once** requires **Send without asking**. The first unnamed line can start work
  before the judge replies. A later rejection removes the line from the call screen and requests
  a stop. Completed actions cannot be undone and accepted speech can remain in Radio history.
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
* [Strict Direct settings on `0fc77621`](https://github.com/beejsbj/radio/blob/f077b6d51c63b51078989813ea573720cad79ef2/docs/proof/T-350/strict.png) show the first-wait cost, the disabled Fast choice, the warning above the buttons and the single-hold rule.
  The synthetic render writes `app/app/build/screenshots/T-292/strict-1x-light.png`. No phone or real speech.

## Current guard and warning checks

With the new tests and the old wording, two of 27 checks failed. The first-wait warning
was missing. None of the 704 px warning about completed work and retained history was
visible when the enabled Fast button first scrolled into view at 2×. With the revised
wording and placement on `0fc77621`, all 44 checks passed without skips. That includes
16 admission, 11 large-text, six layout, ten settings screen and one synthetic render check.

Reproduce the 44 checks on the approved Gradle runner.

```sh
app/build.sh --continue :app:testDebugUnitTest --tests '*FeelAdmissionTest' --tests '*LargeTextTest' \
  --tests '*FeelLayoutTest' --tests '*FeelScreenTest' --tests '*FeelSurfacesScreenshotTest.strictAdmission'
```

`LargeTextTest` scrolls to the enabled Fast button at 360 × 640 dp and 2× text. The whole
warning about completed actions and retained history must fit above it. `FeelAdmissionTest`
checks the first-wait warning in Direct, Auto and explicitly selected Live. The strict settings
show the difference between a single held request and overlapping turns. For the engine side,
run `:call:test --tests '*MixedClaimTimelineTest' --tests '*DirectAdmissionBoundaryTest'` on the
approved Gradle runner. See [the guard proof](../T-312/README.md#direct-admission-after-the-mixed-turn-replay).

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

## Earlier Live admission review before the Direct restriction

On `d8ad8866`, ten of the thirteen new call timelines failed, and Compose lacked the Live warning.
The scripted voice received an unnamed line at 5,250 ms while playing a reply until 5,850 ms.
With a delayed verdict it received the line at 7,150 ms. The three controls passed, as did the
service snapshot test. With the fix, all 59 focused call checks and three app checks passed.

In the disposable runner, omitting pending Live turns or ignoring Live playback each broke a
different test. Forgetting prior activity broke six. Removing the Live wait broke two. Passing
defaults from the service and removing the Live warning each broke its corresponding app test.

After restoration, 605 call and 32 speech tests passed. One of 1,347 app tests initially failed.
An unchanged `VoiceFrontOwnVoiceTest` measured 300 ms after a simulated 1,200 ms wait.
Without edits, all 18 tests in that class and then all 1,347 app tests passed on a fresh runner.
No tests were skipped. The headless Direct render matched the pinned image byte for byte.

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
