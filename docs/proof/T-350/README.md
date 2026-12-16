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

Only the pair above protects the first unnamed line even if the first judge request fails.
Without a usable voice print there is no own-voice gate. Push-to-talk uses the Talk press.
The old defaults remain **Wait for the judge** and **Send without asking**.

* **Send at once** can start work before the call knows whether the judge is on. A later
  rejection can stop a run but cannot undo an action. This option requires **Send without asking**.
* **Send without asking** admits asides while the gate is open and the judge is off.
* **Ask while busy** can send an aside while idle or on a failure before the judge's state is known.

PR #48 supplies admission. PR #59 controls how long the gate stays open.
When integrating both, keep the conversation gate for this exercise. A per-turn gate
can discard a line instead of holding it for a name.

## Reproducing the checks

On the approved Gradle runner, run the following from the repository root.

```sh
app/build.sh :app:testDebugUnitTest --tests '*FeelAdmissionTest' \
  --tests '*CallRuntimeWiringTest.savedStrict*' --tests '*FeelSurfacesScreenshotTest.strictAdmission'
```

* The Compose tests tap each choice, reopen the store and verify what the engine sends or holds.
  They also check the feedback keys, the 10-second expiry and the handling of conflicting saved choices.
* The runtime test injects a synthetic voice print, a fake audio front and a backend with no judge.
  The gate must close with no delivery and release one turn on a verified name. The approval stays on the phone.
* The headless render writes `app/app/build/screenshots/T-292/strict-1x-light.png`.
  This is PR evidence only. No pixel comparison, real calls, voice samples or phone captures.

## Results on b2c28dd5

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
with no skips. [The synthetic Feel screen](https://github.com/beejsbj/radio/blob/a79965996cb2cee782ef04e8a325eed4c55aeb8d/docs/proof/T-350/strict.png) shows the strict selection.
