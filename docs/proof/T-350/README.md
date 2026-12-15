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
