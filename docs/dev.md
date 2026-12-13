# Building, testing and installing Radio

There are two parts: the `cockpit` platform plugin for Hermes Agent (`plugin/`), and the Android app (`app/`). They meet at contract v0 ([docs/contract/v0.md](contract/v0.md)). The plugin tests write the scripted fixtures in `contract/fixtures/v0/`, beside streams captured from the live plugin, and the app tests read both (see that folder's README).

On bjslab, heavy commands go through the job queue (`cockpit resources run`), and every phone step holds the phone lock. Each section below gives the command as CI or an agent runs it.

## Plugin tests

One command, from the repository root:

```sh
plugin/test.sh
```

- With Hermes Agent at `~/.hermes/hermes-agent` (or `HERMES_AGENT_DIR`), it runs every test, including the adapter tests that load the plugin through Hermes Agent's own plugin discovery and routing. It uses Hermes Agent's virtualenv, and installs a pinned pytest into `plugin/.testdeps` with `uv`.
- Without Hermes Agent, it runs only the contract, key-store and event-hub tests.
- `COCKPIT_RECORD_FIXTURES=1 plugin/test.sh` rewrites `contract/fixtures/v0/` from the tests. Without it, a test fails when its output differs from the recording. Commit changed recordings with the change that caused them, then run the app tests.

On bjslab:

```sh
cockpit resources run --profile local-small -- plugin/test.sh
```

## App build and tests

One command, from the repository root:

```sh
app/build.sh testDebugUnitTest assembleDebug
```

- It needs JDK 17 and an Android SDK with `platforms;android-37.1` and `build-tools;36.0.0`. Point at the SDK with `ANDROID_HOME`, or with `sdk.dir` in `app/local.properties` (not committed).
- Every version is pinned in `app/gradle/libs.versions.toml`, and the wrapper pins Gradle 9.6.0 by checksum.
- `gradle.properties` fits the build in bjslab's 2 GiB queue slot: a 768 MiB heap, Kotlin compiling inside Gradle's own process, one worker, and a 512 MiB test JVM (Robolectric needs more than the 256 MiB that was enough before). Larger Gradle heaps were OOM-killed there.
- `build.sh` runs `./gradlew --no-daemon --max-workers=1` with `-Dorg.gradle.jvmargs=` set to `gradle.properties`'s value. Gradle prefers `~/.gradle/gradle.properties` to the project's, and bjslab's sets `-Xmx2g`, so a plain `./gradlew` there gets a 2 GiB heap and a cold build is OOM-killed in the slot. A command-line `-D` wins over both files.
- The unit tests run the backend client against MockWebServer serving the contract fixtures, and the conversation reducer against the fake backend loaded from the same fixtures, including a reply captured from Hermes Agent. `ConversationScreenTest` draws the conversation screen with Compose under Robolectric (API 34: Robolectric runs API 35 and later only on Java 21) and feeds it that captured reply one event at a time.
- The debug APK lands in `app/app/build/outputs/apk/debug/app-debug.apk`.
- **One debug key, kept outside the repo (T-233).** Every debug build, on every host, is signed with the same key, so any debug APK installs over any other and over the Radio already on the phone. The key is **not in the repository**: it is the keystore bjslab's `~/.android/debug.keystore` holds (PKCS12, alias `androiddebugkey`, password `android`), and a public repo would let anyone sign an APK that Android accepts as an update to Radio, with Radio's data and device key.
  - **Where it lives.** `~/.cockpit-radio/debug.keystore` on a build host, mode 600. On the Mac: `mkdir -p ~/.cockpit-radio && ssh bjslab 'cat ~/.android/debug.keystore' > ~/.cockpit-radio/debug.keystore && chmod 600 ~/.cockpit-radio/debug.keystore` (don't overwrite the Mac's own `~/.android/debug.keystore`; other projects use it). On bjslab the same file is `~/.android/debug.keystore`: `export RADIO_DEBUG_KEYSTORE=$HOME/.android/debug.keystore`, or copy it to `~/.cockpit-radio/`. To use another path, pass `-Pradio.debugKeystore=PATH` or set `RADIO_DEBUG_KEYSTORE`.
  - **Missing key.** An assemble or install task fails at once with a message saying where to get it. Tests don't need it.
  - **Daytona.** The runner never uploads files named `*.keystore`, `*.jks`, `*.p12`, `*.pem` or `*.key`. Stage a copy in the upload root under another name (untracked, not ignored by git), and point the sandbox at it: `RADIO_DEBUG_KEYSTORE=$PWD/signing/debug-key.bin sh -c 'cd app && ./gradlew assembleDebug'`. `signing/` is in `.gitignore`, and the build refuses to run while git tracks anything under a `signing/` folder or any `*.keystore`, `*.jks`, `*.pkcs12`, `*.p12`, `*.pfx`, `*.bks`, `*.jceks`, `*.pk12`, `*.p8`, `*.pem` or `*.key` (`app/check-tracked-keys.sh`, tested by `app/test-check-tracked-keys.sh`). Still: never stage it inside a checkout you will commit from.
  - **Guard.** `.gitignore` ignores `*.keystore`, `*.jks`, `*.pkcs12`, `*.p12`, `*.pfx`, `*.bks`, `*.jceks`, `*.pk12`, `*.p8`, `*.pem`, `*.key` and `signing/`. Every build runs `checkNoTrackedKeys` (`app/check-tracked-keys.sh`), which fails while git tracks any of those names (any case, any odd characters in the name) or anything under a `signing/` folder, and also fails, with a plain message, when it can't look (git missing, an unreadable index, a `.git` git can't use such as a dangling link, `GIT_DIR` pointing nowhere, no temporary directory in a checkout; an unusable `TMPDIR` is refused on Linux and falls back on macOS). `GIT_DIR` overrides the folder's own `.git`: the guard then checks the repository `GIT_DIR` names. Git decides what is a checkout, so a subfolder, a `git worktree` and a submodule are all read. It skips only where git says there is no repository and no `.git` of any kind exists here or above, such as a Daytona upload. `app/test-check-tracked-keys.sh` tests it; `app/proof/mutate-check-tracked-keys.sh` breaks it twenty-three ways and checks the test notices each.
  - **Check a build.** `apksigner verify --print-certs app-debug.apk` should show certificate SHA-256 digest `8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca` on every host. If the key is ever rotated, only the file (and this digest) changes.
- **Gradle download.** `gradle-wrapper.properties` points at Gradle's GitHub release (`github.com/gradle/gradle-distributions`), the same zip the pinned checksum covers, because `services.gradle.org` is blocked on Daytona. The daytona-run runner's own URL rewrite only looks at a wrapper at the upload root, and this one is in `app/`.
- The app talks to `http://<bjslab tailnet address>:8643/cockpit/v0`. Build against another backend with `-Pcockpit.backendUrl=…`.

On bjslab:

```sh
export ANDROID_HOME=/home/admin/android-sdk
cockpit resources run --profile local-small -- app/build.sh testDebugUnitTest assembleDebug
```

## Installing the plugin on bjslab

Every install, config change and restart holds the plugin lock.

```sh
lock="flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock"
$lock plugin/install.sh
$lock plugin/restart-gateway.sh T-207 "load cockpit plugin"
```

- `install.sh` copies `plugin/cockpit/` to `~/.hermes/plugins/cockpit/` and writes the commit it came from to `INSTALLED_FROM` there. It enables the plugin, writes `platforms.cockpit` to `~/.hermes/config.yaml` (listen on `<bjslab tailnet address>:8643`), and runs `sync-routes.sh`. It refuses to run when Hermes Agent's core checkout has changes, and checks the core again afterwards. It never touches the core.
- `restart-gateway.sh` restarts the gateway only when no run is active, and appends a line to `/home/admin/.cache/cockpit-radio/gateway-restarts.log`.
- `uninstall.sh` undoes the install: it disables the plugin and its platform, removes the `cockpit-*` routes from `gateway.profile_routes` (keeping every other route), and removes the plugin's files. It copies `config.yaml` to `config.yaml.bak-<time>-cockpit-uninstall` first. Device keys are kept. Its test runs it against a throwaway copy of a config with a stub `hermes`, because the real `hermes config set gateway.*` also nudges the running gateway.

**A new bot needs a route.** Hermes Agent runs a message in a bot's profile only when `gateway.profile_routes` says so. `sync-routes.sh` writes one route per served profile (`cockpit-<bot>`). After adding a profile, run it again and restart the gateway. Until then, Radio gets `503 bot_not_routed` for that bot.

## Publishing the app build (T-235)

After a merge to main is deployed, publish main's debug APK, so Radio's "Check for updates" finds it. On bjslab, in a checkout at the merge commit:

```sh
export ANDROID_HOME=/home/admin/android-sdk
cockpit resources run --profile local-small -- app/build.sh assembleDebug
plugin/publish-app.sh app/app/build/outputs/apk/debug/app-debug.apk
```

- `publish-app.sh` reads the version out of the APK (`aapt2`), the SHA from `HEAD`, and refuses an APK built from another commit, older than the published one, of another package, or not signed with the shared debug key (`apksigner`; the key's public digest is in the script, `COCKPIT_SIGNER_SHA256` overrides it after a rotation). It copies the APK (named with its checksum, so republishing a version is one atomic swap) and `latest.json` into `~/.hermes/plugin-data/cockpit/app/` (`COCKPIT_APP_DIR` overrides); the running plugin serves from there, so it needs no gateway restart. The plugin code itself (the two routes) still arrives with the usual `plugin/install.sh` and gateway restart.
- Check it with the device key: `GET /cockpit/v0/app/latest` should show the merge's SHA.
- **Merge subagents:** run this after deploying, as the last step of every merge to main that changes the app. Build from a full clone of main (`git fetch --unshallow` first if it is shallow: the build refuses a shallow clone, whose count is its depth).
- **Version numbers (`app/git-version.sh`):** `versionCode` is the number of commits on main the build contains. On a branch it is the count where the branch left `origin/main`, not the branch's own, so a branch build put on the phone for a proof never outranks main's next build (Android refuses a lower `versionCode` over a higher one, and Radio can't be uninstalled without losing its models). `versionName` carries HEAD's short SHA either way. `app/test-git-version.sh` tests the rule. Daytona uploads and other `.git`-less builds pass `-Pcockpit.versionCode=N -Pcockpit.sha=SHA`.

## Device keys

```sh
plugin/issue-key.sh radio-s23 /home/admin/.cache/cockpit-radio/radio-s23.key
```

This issues the device's key, writes it to a new 0600 file for provisioning, and stores it in Bitwarden as `COCKPIT_RADIO_DEVICE_KEY`. It never prints the key. Issuing again for the same device revokes the earlier key.

To list or revoke, from `~/.hermes/plugins`:

```sh
python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json list
python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json revoke radio-s23
```

Revocation takes effect on the next request, with no restart.

## Installing the app on the phone

From bjslab, under the phone lock:

```sh
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/install-on-phone.sh app/app/build/outputs/apk/debug/app-debug.apk /home/admin/.cache/cockpit-radio/radio-s23.key
rm /home/admin/.cache/cockpit-radio/radio-s23.key
```

The script sets media volume to zero, installs the APK, and drops the key into the app's private files with `run-as`. The app moves the key into its keystore-backed vault on start and deletes the drop file, and the script checks that it did. Leave out the key file to reinstall without reprovisioning.

## Checking the live plugin by hand

```sh
plugin/proof/ask-bot.sh /path/to/keyfile otto "reply with just the word ready"
```

This sends one message and prints the bot's events until the turn completes. Keep prompts short: these are Burooj's live bots.

## Calls (T-211)

A call is push-to-talk in direct mode: tap **Talk**, speak, tap **Send**. The phone recognises the speech, sends the transcript to the bot as a voice turn (contract: `kind: "voice_turn"`), and speaks the bot's reply. Open one from a conversation's call button.

- **Modules.** `app/call` is the call engine, pure Kotlin with no Android; `./gradlew :call:test` runs its timeline tests (seam 1) on a plain JVM. `app/speech` is soniqo's speech SDK, copied (see `app/speech/UPSTREAM.md`); the app's audio front (`voice/VoiceFront.kt`) and call runtime (`calling/`) sit on both.
- **Models.** Not in the repository. The first call downloads about 340 MB from Hugging Face into the app's private files, `files/models` (Silero VAD, Parakeet-EOU 120M, Kokoro 82M, and Smart Turn v3.2 for hands-free turns; licenses in `app/speech/NOTICE`), and the call screen shows the progress. On a metered network it asks first. An interrupted download resumes where it stopped, and ending the call doesn't stop it. Later calls load the models from there. They can also be pushed over ADB instead (`app/speech/UPSTREAM.md`).
- **No audio is kept.** In a push-to-talk call the microphone runs only while Talk is on; in a hands-free call (the default) it runs for the whole call, until it ends or something interrupts it. Either way, samples pass through memory to the recogniser (and, hands-free, the turn model and the keyword spotter) and are dropped. Only the transcript leaves the phone.
- **Locked phone.** `CallService` is a foreground service (microphone and media playback) with a silent notification, so a call keeps going with the screen off. Started from the app it holds the microphone; started by intent from a shell it holds media playback only, and the first press of Talk in the app adds the microphone.
- **Start a call from a shell** (no screen needed):

  ```sh
  adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
    -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto
  adb shell dumpsys activity services dev.burooj.cockpitradio   # the running call
  adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
    -a dev.burooj.cockpitradio.action.END_CALL
  ```

- **The locked-phone proof** runs all of that on bjslab under the phone lock, refusing to run unless the phone is locked and on Wi-Fi:

  ```sh
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/call-locked-proof.sh app/app/build/outputs/apk/debug/app-debug.apk
  ```

## Voices (T-212)

In direct mode the phone speaks each bot's reply in that bot's own voice, so Otto and Rose can be told apart by ear. Two speech engines sit behind the same speech SDK interface (`voice/VoiceEngine.kt`), and each bot has a voice in each.

- **Which engine speaks.** `VoiceEngine.Default`, set from the bake-off table in [docs/research/2026-12-13-voice-bakeoff.md](research/2026-12-13-voice-bakeoff.md). To try the other one on a call from a shell, add `--es engine kokoro` (or `supertonic`) to the `START_CALL` intent above. The first call on an engine downloads that engine's models; the Feel page switch comes later (spec story 64).
- **Which voice a bot speaks in.** The backend decides. The bot list carries `voice: {"kokoro": …, "supertonic": …}` for each bot (`docs/contract/v0.md`), and the call picks the active engine's id when it opens. A bot with none is spoken in the engine's default voice.
- **Changing a bot's voice.** The picks that ship are `PROVISIONAL` in `plugin/cockpit/voices.py`. To change one without a code change, set it in `~/.hermes/config.yaml` on bjslab and restart the gateway (plugin lock, restart log, as above):

  ```yaml
  platforms:
    cockpit:
      extra:
        voices:
          rose: {kokoro: bf_emma, supertonic: F5}   # either engine may be left out
  ```

  The ids must be in the plugin's catalogue (`KOKORO_VOICES`, `SUPERTONIC_VOICES`); anything else is ignored and logged as "ignoring a voice in the plugin's configuration". A new voice means extending the catalogue and, for Kokoro, `VoiceAssets.KOKORO_ENGLISH_VOICES` in the app.
- **Kokoro's English voices.** The SDK downloads one voice per language, so only `af_heart` is English. `VoiceAssets` fetches the other eight English presets (1 KB each) from the same Hugging Face revision when a Kokoro call opens. A voice that is missing on the phone (offline at the first call, or a voice the plugin names that the app doesn't have) is spoken in the engine's default voice and logged once (`RadioVoiceFront`); it never fails the reply.
- **Supertonic's models.** Fetched only when a call is set to speak with Supertonic, after the same metered-network prompt, which states about 555 MB. They are pinned to a Hugging Face commit and checked against SHA-256 (`app/speech/UPSTREAM.md`, change 2).
- **Hearing the samples.** The bake-off renders a line per bot in each engine to WAV files (see the research note for where they are). `python3 app/proof/make-sample-spec.py` writes the list from the plugin's voice table.
- **Running the bake-off again** (debug build, phone locked, media volume 0, nothing plays):

  ```sh
  python3 app/proof/make-sample-spec.py > /tmp/samples.json
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/bakeoff-locked-proof.sh app/app/build/outputs/apk/debug/app-debug.apk /tmp/samples.json out-dir
  ```

  It installs the APK, starts `VoiceBenchmarkService` by `am start-foreground-service`, waits for it, and pulls back `results.json` and the WAVs. `app/proof/bakeoff-table.py out-dir/results.json` prints the table.

## Delivering messages when Radio is closed (T-228)

A message Burooj sends is queued on the phone first (T-210), then delivered by the **outbox**. Two things run it, and never at once:

- **The in-app runner** (`OutboxRunner`, in the view model's scope) delivers while Radio is open, retrying after one to thirty seconds. It stops with the screen.
- **The background worker** (`OutboxWorker`, WorkManager) delivers when Radio is closed. Sending, retrying a failed message, and stopping the app with something still queued each ask for one pass (`WorkManagerOutboxScheduler`, unique work `outbox-drain`, `NetworkType.CONNECTED`).

How it behaves:

- **One drain at a time.** Both use the one `Outbox` of the process (`RadioGraph`), whose lease (a mutex) lets one drain run; the other waits, then finds the queue empty. A drain cancelled mid-send lets the lease go, and the message, still queued, is sent again under the same id, which the plugin answers as a duplicate.
- **A network is not the tailnet.** The `CONNECTED` constraint only says the phone has some network. The plugin is on the tailnet, so a pass that can't reach it ends with `Result.retry()`: WorkManager runs it again after a wait that grows by 20 seconds each time (linear, so a long outage doesn't push the next try hours away; Android caps it at five hours). The message stays queued and is never marked not sent. Only a refusal that can never succeed (an unknown bot) marks it, as before.
- **Logcat.** The worker logs `Delivered the queue` or `Can't reach the backend yet, will try again` under the tag `CockpitRadioOutbox`.

Phone proof, with the phone locked (debug builds have a receiver that queues a message from a shell, because there is no screen to type on):

```sh
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/proof/background-send-proof.sh app/app/build/outputs/apk/debug/app-debug.apk
```

It force-stops Radio, queues "test from Radio's background sender, no reply needed" to Otto, waits for the worker's log line, and asks the plugin's history route (`plugin/proof/history-check.sh`) whether the message is there exactly once.

## Hands-free turns (T-213)

Calls are hands-free by default: the microphone stays on for the whole call and the call engine decides when each turn ends. Push-to-talk is still there: start a call with `--ez hands_free false`.

- **How a turn ends.** After each short pause (300 ms of silence), Smart Turn v3.2, the turn model, judges from how the speech sounds whether Burooj has finished. A pause it calls complete ends the turn; one it calls unfinished keeps the turn open, for up to 3 s of pause. Saying "send now" (or tapping **Send now**) ends the turn at once; "hold on" keeps it open through any pause until he speaks again, for up to 30 s of silence. A phone call or another app taking the audio stops the microphone and sends what was heard; the chip says **Mic off**, and tapping **Send now** starts it again. The pause slider, the fallback method, ends a turn after a fixed pause instead (1.2 s by default). The settings are `CallSettings` in `app/call`; the Feel page (T-214) will expose them. Rules: `app/call/.../HandsFreeTurns.kt`; timelines: `HandsFreeTurnsTimelineTest`.
- **How long it takes.** In hands-free calls the recogniser transcribes while Burooj speaks, so only the last moment is left at a pause, and the turn model runs once that pause's transcript is in (side by side, the two slowed each other several-fold). A command phrase counts when the keyword spotter hears it, or when Burooj says it on its own after a pause. A transcript that only ends in one ("tell Rose to hold on") waits up to 1 s for the spotter, which lags by about 650 ms, and without it the words stay in the turn: losing Burooj's words is worse than missing a command (provisional). A late hit never reaches into the next turn. On the S23+, with synthetic speech and the phone locked, a finished turn ended a median 1.9 s after the speech (p90 2.2 s), and about 0.6 s at the start of a call; `docs/proof/T-213/README.md` has the breakdown.
- **While a reply plays,** speech and command phrases are ignored, so the bot's own voice coming back is never taken as a turn. Barge-in (T-217) replaces this.
- **The turn model** is soniqo's audio-in export of pipecat's Smart Turn v3.2 (`soniqo/Smart-Turn-v3.2-ONNX` at `b48fdbe2`, int8, 11.1 MB, BSD-2-Clause). The app downloads it with the other speech models (`SpeechModels`), for push-to-talk calls too, so there is one model set and one shared download. It runs on ONNX Runtime's Java API (`onnxruntime-android` 1.27.0), the same release soniqo's native library is built with, so the APK keeps one `libonnxruntime.so` (`pickFirsts` in `app/app/build.gradle.kts`).
- **The keyword spotter** is soniqo's streaming spotter running sherpa-onnx's GigaSpeech keyword-spotting Zipformer (`sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01`, Apache-2.0). Its files are rearranged into the layout soniqo's spotter reads and pushed to the phone; the app does not download them. Without them, hands-free calls still work, and the command phrases count only when said on their own after a pause (the log says `keyword spotter off`). To build and push, on bjslab:

  ```sh
  app/models/kws/build-bundle.sh /tmp/radio-kws
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/push-private-files.sh /tmp/radio-kws models_kws
  ```

  The bundle is about 14 MB on the phone. With Smart Turn (11.1 MB), T-213 adds about 25 MB to the speech models.
- **The latency proof** plays synthetic speech into a real call in place of the microphone (debug builds only, `--es proof_audio DIR`, never sending a turn to the bot) and logs the time from the end of the speech to the end of the turn. Make the audio with Kokoro voices on any machine, then run the proof on bjslab with the phone locked:

  ```sh
  uv run --with kokoro-onnx --with scipy python -I app/proof/turn-latency/make_utterances.py kokoro-v1.0.onnx voices-v1.0.bin /tmp/utterances
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/turn-latency/turn-latency-proof.sh app/app/build/outputs/apk/debug/app-debug.apk /tmp/utterances /tmp/radio-kws > proof.log
  python3 -I app/proof/turn-latency/summarise.py proof.log /tmp/utterances/utterances.tsv
  ```

  Kokoro's model files are `kokoro-v1.0.onnx` and `voices-v1.0.bin` from `thewh1teagle/kokoro-onnx`'s `model-files-v1.0` release.

## Cues (T-219)

Hermes speaks short cues by ear: "Heard you.", "Working on it.", "Done.", "Switching to <bot>.", "Needs a yes or no.", "Switching to direct mode.", "No signal." They are pre-rendered, never spoken on demand.

- **Which event plays which cue.** The call engine decides (`CallAction.PlayCue`, tested in `CuesTimelineTest`): heard you when a turn is sent; working at the first tool a turn starts; done when that turn's reply is ready (only after a working); switching when the judge says Burooj addressed another bot; needs a yes or no on an approval request; switching to direct mode when live mode is lost; no signal when the network goes or a turn gets no answer.
- **Rendering.** `CueLibrary` renders them with on-phone Kokoro (the models the call already uses; no download, no paid service) into `files/cues/<cue>.<hash>.wav`. The hash covers engine, voice and text, so a changed voice renders again and removes the old file. "Switching to <bot>" is one clip per bot, from the bot list. Rendering happens when the app opens, when a call starts and when the voice or bot list changes, never when a cue is due; a cue not rendered yet is skipped.
- **Voice.** `RadioSettings.cueVoice` is the one place the cue voice is chosen. Empty is the engine's default voice, until T-212 picks Hermes's.
- **Switch.** `RadioSettings.cuesEnabled`, on the Feel page (Bot list, top right), which T-214 grows.
- **Playback.** `CuePlayer` plays from memory at the device's output rate on a low-latency track, through the call's audio path. Each cue logs `cue_played` (and `cue_presented`) to logcat tag `RadioCue` with `System.nanoTime` stamps.
- **Time a cue on the phone** (debug build only; the call service is exported only there, behind the shell's DUMP permission):

  ```sh
  adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
    -a dev.burooj.cockpitradio.action.DEBUG_CUE --es event heard_you   # needs an open call
  # events: heard_you working done switching needs_yes_or_no switched_to_direct no_signal
  # settings: -a ...DEBUG_SETTING --ez cues false --es cue_voice af_heart|default --es bots otto:Otto,rose:Rose
  ```

  The whole proof, under the phone lock, with media volume held at 0: `app/proof/cue-latency-proof.sh APK OUTDIR [RUNS]`, then `python3 app/proof/cue-latency-table.py OUTDIR/cue-latency-logcat.txt`.

Hands-free (T-213) keeps the microphone open while a cue sounds, so the recogniser may hear a cue. The player tells the engine what a cue says and when it sounds (`CallEvent.CueSounding`, which names its cue; the engine takes the earlier of when it asked for the cue and when the report is stamped). The engine takes a cue's own words out of a stretch of speech that began after the cue did (`CueEcho`): all of it when it is the cue's phrase (same number of words, each the word or a near mishearing starting with the same letter: "hurt you"), or else the cue's exact words at its start or end ("heard you wait" keeps "wait"). Everything else he says is his, however long it runs. A stretch that is only the cue's words, or that the recogniser wrote nothing for while it began inside a cue's window, does not clear a waiting "hold on" and does not move the pause (a turn model verdict on an echo's pause can't match his); only a stretch that carries his words does. A partial echo, though ("you" during "hold on"), carries a word that is not the cue's whole phrase, so it counts as his words, by design: it joins his turn and can clear the hold. A turn made only of short stretches (at most 4 words; the longest cue has 5, "Needs a yes or no.", which is matched whole on its own) that began while a cue sounded is **quiet**: sent without "heard you", its tools play no "working" or "done", and a refusal or timeout plays no "no signal" either. A quiet turn plays no cue at all, so a leak that comes back with every cue cannot chain through any cue (each loop would cost a backend turn). The price: a real request of four words or fewer that begins while a cue sounds gets no cues. Real requests of five words or more keep their "heard you". A command phrase ("send now", "hold on") heard while a cue sounds, or up to 0.6 s after, is ignored unless said in speech that began before the cue. A cue that never reports its end stops counting after 4 s.

Known limits (T-249, tune on phone logs): a partial echo ("you") reaches the bot once as a turn, and that quiet turn plays no cue, so it cannot loop (that turn's own cues can leak once more: a real turn has its cues, and each leaks once); "here you" or "hear you" said alone as a whole stretch, or "work on it" for "Working on it.", is taken for the cue; "I heard you" loses "heard you"; a one-word cue ("Done.") is taken out only when it is exactly the stretch. Also (Haiku, T-249): real phrases with the cue's word count and near-matching words starting with the same letters are dropped whole if they start during that cue ("sending to Rose" during "Switching to Rose.", "no sign", "switch to direct mode"); "done the depot is ready" sends a stray "done" during "Done."; a real "no" during "Needs a yes or no." gets no "heard you" (a turn made only of speech heard in a cue's window is quiet); an echo that starts after his transcript and the spotter's hit for "hold on" arrives more than 0.6 s after the cue ended (Opus S2e) still splits his turn, because the hit is no longer inside the cue's window.

An interruption (a phone call, another app's audio) holds the cues, so none plays over someone else's audio, and a cue the worker had already taken doesn't play either. **Choice (Opus 3 on a0b8a54):** the cues come back when a phone call ends (the audio mode returns to normal) or when Burooj opens the gate again. After another app takes the audio they stay held until he opens the gate, because Radio drops its focus request when its reply stops, so there is no signal for "focus regained". Not yet proven on the phone: whether the echo canceller already keeps a cue out of the microphone, and the mode/gate wiring in `VoiceFront` (native audio, no unit test). Known follow-up: a cue's words can leak into a push-to-talk turn (T-249).

