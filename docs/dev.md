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
- **Models.** Not in the repository. The first call downloads about 330 MB from Hugging Face into the app's private files, `files/models` (Silero VAD, Parakeet-EOU 120M, Kokoro 82M; licenses in `app/speech/NOTICE`), and the call screen shows the progress. On a metered network it asks first. An interrupted download resumes where it stopped, and ending the call doesn't stop it. Later calls load the models from there. They can also be pushed over ADB instead (`app/speech/UPSTREAM.md`).
- **No audio is kept.** The microphone runs only while Talk is on; samples pass through memory to the recogniser and are dropped. Only the transcript leaves the phone.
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
  # settings: -a ...DEBUG_SETTING --ez cues false --es cue_voice af_bella|default --es bots otto:Otto,rose:Rose
  ```

  The whole proof, under the phone lock, with media volume held at 0: `app/proof/cue-latency-proof.sh APK OUTDIR [RUNS]`, then `python3 app/proof/cue-latency-table.py OUTDIR/cue-latency-logcat.txt`.
