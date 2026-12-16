# Choosing admission in Feel (T-350)

For T-314, first confirm the backend judge is off. Feel does not turn it on or off.
Enrol your voice and select **Hands-free** and **Direct**. Under **Lines that name no bot**,
choose **Wait for the judge** and **Always ask**. Enable **Spoken cues** to hear
“Who was that for?” The hold works silently too.

With the gate open, start a request with “Otto, …” to send it directly.
Otherwise say “Otto” or “for Otto” within 10 seconds of the hold to send the held words.
One name sends **all** lines still in their own 10-second windows together.
For an aside, let it expire or give a new, fully addressed request.
A call started locked never approves by voice.

## Safety and integration

Only the pair above keeps the first unnamed line out of the bot even when idle and the first
judge request fails. This is a bot admission rule. The app sends the transcript to the backend
on the first addressing request. With the chain off, the backend returns `no_judge` before
bot or provider work, and the app remembers that answer for this call.
Without a usable voice print there is no own-voice gate. Push-to-talk uses the Talk press.
The old defaults remain **Wait for the judge** and **Send without asking**.

These two choices apply in **Direct**. Feel hides them in Live. In Auto they apply after the
switch to Direct. With a voice print, Live keeps its previous choices, **Wait for the judge**
and **Send without asking**. With the judge off it can send an unnamed line to the live voice.
Already admitted, unanswered Live turns can reach the bot on fallback. Choose Direct before
starting the call to apply the stricter check from the first line.

* **Send at once** can start
  work before the call knows whether the judge is on. A later rejection can stop a run but cannot
  undo an action. This option requires **Send without asking**. With the own-voice gate, Live
  always waits for the judge step, which uses the phone's rules when the judge is off.
* **Send without asking** admits asides while the gate is open and the judge is off.
* **Ask while busy** needs a name if the call is waiting for a reply or playing one at any point
  from the first words through the Direct decision. An interruption or delayed verdict
  cannot make those words idle. An idle aside can still go through, including on an initial failure.

PR #48 supplies admission. PR #59 controls how long the gate stays open.
When integrating both, keep the conversation gate for this exercise. A per-turn gate
can discard a line instead of holding it for a name.

## Reproducing the checks

On the approved Gradle runner, run the following from the repository root.

```sh
app/build.sh :call:test --tests '*DirectFeelScopeTimelineTest' --tests '*BusyAdmissionTimelineTest' --tests '*LiveDirectSplitTimelineTest' \
  --tests '*AsidesTimelineTest' :app:testDebugUnitTest --tests '*FeelAdmissionTest' \
  --tests '*CallRuntimeWiringTest.savedStrict*' --tests '*CallServiceCallAudioTest.servicePasses*' \
  --tests '*FeelSurfacesScreenshotTest.strictAdmission'
```

* The Compose tests tap each choice, reopen the store and verify what the engine sends or holds.
  They also check the feedback keys, the 10-second expiry and the handling of conflicting saved choices.
* The service test delays a fake voice lookup, changes Feel and inspects the runtime at the start
  boundary. It must receive the original strict snapshot. No models or network start.
* The separate locked runtime test passes saved settings directly to a harness with synthetic voice
  checks, a fake audio front and a backend with no judge. It checks zero bot turns before a name,
  one after a verified name, and phone-only approval. It does not check backend transcript privacy.
* The call timelines use a scripted live voice and Direct bot. They check pending audio, playback,
  delayed recognition and verdicts, interruptions, fallback, End, named requests and idle speech.
* The headless render writes `app/app/build/screenshots/T-292/strict-1x-light.png`.
  This is PR evidence only. No pixel comparison, real calls, voice samples or phone captures.

## Direct scope review

`DirectFeelScopeTimelineTest` covers the app’s mode policy with a scripted voice. It checks the
historical choices in Live, activity before fallback, a turn ending on the fallback tick and
strict admission through a cue change. The saved snapshot still records the selected choices.
`FeelAdmissionTest` checks that the controls disappear in Live and that a saved selection
survives Auto fallback. `CallRuntimeWiringTest` waits for each voice verdict on the runtime
queue and checks for premature dispatch before the verified claim.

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
