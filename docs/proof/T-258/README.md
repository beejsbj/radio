# T-258: a download started on Wi-Fi no longer carries on over mobile data unasked

Consent used to be decided once, when a call started or joined a download. A download begun on Wi-Fi was never asked about again, so if Wi-Fi dropped the rest (up to about 330 MB with Kokoro, 555 MB with Supertonic) came over mobile data.

## What changed

- `ModelPlatform.networkChanges(context)`: the network as it changes (real: the default network's capabilities, `registerDefaultNetworkCallback`; tests: a flow they drive).
- `SpeechModelStore.fetch` watches it while the download runs. If the network is metered and Burooj has not agreed (`consentGiven`) to this engine's download, it stops the download with `DownloadNeedsConsent(bytes left, mobile)`. An agreed download is left alone.
- The real `ensure` (now `DeviceModelPlatform`) checks its job on progress reports (about every megabyte), so a stop throws out of the read loop and leaves the `.tmp` file (`ModelStopTest`: not retried, partial file kept, next download resumes by Range). **Not on a file's last report** (round 2): the download reports once more after the last byte, before the size check and rename; stopping there left a whole `.tmp`, and the next `Range: bytes=<size>-` got 416 from HF, forever.
- Soniqo's copy changed in one more spot (round 2, `app/speech/UPSTREAM.md` divergence 3): a `.tmp` the server answers 416 to is dropped and the file fetched again, so a stuck partial heals whatever left it.
- `VoiceFront.prepare` catches the stop and asks again through `awaitDownloadDecision` with `paused = true`; the call shows `CallPhase.NeedsDownloadConsent(paused = true)`: "Wi-Fi dropped, so the download paused. About N MB left, on mobile data. Carry on? Or wait: it carries on by itself on unmetered Wi-Fi.". On a yes it fetches again; on a no it fetches no more.
- The Preparing line now says "The download carries on if you end the call, unless Wi-Fi drops."

## Criteria

- Running download not agreed to stops on a metered network, and the call asks again: `SpeechModelStoreTest` "a download not agreed to stops when the network becomes metered, and asks again" (no more fetched after the stop, no longer downloading, consent needed with the bytes) and `VoiceFrontPrepareTest` "a download stopped by a metered network asks again, and a yes resumes it" / "...and then refused fetches no more". Red first: before the store watched the network the store test failed (nothing watching); mutation on the final code (the throw disabled) turns the store test red and leaves the other six green.
- A download Burooj agreed to carries on: "a download Burooj agreed to carries on when the network is metered", and Wi-Fi coming back does not stop one on Wi-Fi.
- A stop never leaves a whole `.tmp`: `DeviceModelPlatformTest` runs the real `ensure` against a local server (3 MB body, throttled), flips the network to Mobile after bytes have landed, and asserts `DownloadNeedsConsent`, one partial `.tmp` (0 < size < 3 MB), no second request. Mutation: replacing `job.ensureActive()` with nothing turns it red (the other test in the class stays green). The rule itself ("not on a file's last report") has unit tests, red against a stub that returned true.
- A `.tmp` that is already whole (or longer) no longer strands the download: `ModelStopTest` "a file left whole in its tmp by a stop at the end downloads again, from the start". Red on 9060acf (416 after retries); requests `[null, "bytes=SIZE-", null]` after the fix.
- The status line says why the download paused: `CallStatusLineTest`; `VoiceFrontPrepareTest` asserts a stop reaches the listener marked as a pause, not as a first ask.
- The download resumes by Range once he agrees: `ModelStopTest` (a stop from the progress callback keeps the partial file; the next call asks only for the rest). On the phone: `not run: no ADB (phone off Wi-Fi)`. Recipe: start a call without the models on Wi-Fi, switch Wi-Fi off at about 20%, see the prompt, tap Download, see it finish, check `ModelManager.areModelsReady`.

- A waiting call resumes automatically when Android reports the active network is unmetered and validated, so with no VPN up, Wi-Fi with a sign-in page leaves the prompt up (see Not done for VPNs). An ordinary download on unmetered Wi-Fi does not wait for validation. The store checks again before starting the transfer. Only tapping Download grants metered consent, and End call cancels the wait. `CallDownloadConsentTest` exercises the call with a synthetic download. `SpeechModelStoreTest` covers stale notifications and the network changing before a scheduled transfer starts. Phone verification of automatic Range recovery is pending.

## Not done

- **A sign-in page under a VPN is not caught.** With Tailscale up the active network is the VPN, and Android reports an app VPN as validated without probing it (AOSP `NetworkMonitorUtils.isValidationRequired`; `Vpn.java` asks for validation only for platform VPN profiles). A waiting call would then start the download and could end in "voice didn't load". Not checked on the phone.
- The stop is checked at progress reports, so up to about 1 MB more can arrive after the network changes.
- "About N MB left" can overstate: it is the engine's whole size less what the store counted, not less what the `.tmp` already holds (`modelDirFile` is private to `:speech`). The prompt says "about".
- Two calls that join one download each get their own prompt.
- `VoiceBenchmarkService` (debug build only) calls `ModelManager.ensureModels` directly, so it bypasses the store's consent. Left alone: debug-only, and routing it through the store is its own change.
- For the phone run: Tailscale's VPN is the default network while it is up; how it reports metered/unmetered decides whether the stop fires. Check with Wi-Fi off and the VPN on, and with the VPN off.

## Proof (final commit)

- Round 2, on the Mac lane (bjslab's one slot was held by another job): `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: app 565, call 142, speech 17; 0 failures. `assembleDebug` (own run): BUILD SUCCESSFUL.
- Round 1 (9060acf): app 489, call 104, speech 16; 0 failures.
