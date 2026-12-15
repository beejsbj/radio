# T-212 review fixes: proofs

Code head `b9273bb` (PR #6 fixes merged with `main` at `4ea73ca`: T-210, T-228, T-232). Later commits on the branch add proof logs only. Every job ran on bjslab through `cockpit resources run --profile local-small`, tests and `assembleDebug` as separate jobs.

| Proof | Result | Log |
|---|---|---|
| Plugin tests (`plugin/test.sh`, with Hermes Agent) | passed, 72 | `final-plugin.log` |
| App unit tests | passed, 125, 0 failed | `final-unit-app.log` |
| Speech and call unit tests | passed, 12 and 14 | `final-unit-speech-call.log` |
| `assembleDebug` | passed; 74,811,795 bytes, sha256 `aa14f878...060d55b` | `final-assemble.log` |
| APK size against `main` (`4ea73ca`) | 74,746,055 bytes; this branch is +65,740 bytes (+0.09%) | `main-assemble.log` |

## Tests red first

| Test | Red evidence | Why it failed |
|---|---|---|
| Plugin: a voice configured as a list or mapping | `red-plugin-unhashable.log` | `TypeError: unhashable type: 'list'` out of `parse_config` |
| Speech: Supertonic pinned, hashed, sized, floored | `red-speech-gradle.log` | 7 of 12 `SupertonicDownloadTest` tests failed on the assertions: revision was `main`, no hash, planned size ~4 MB not ~555 MB, a bad file was accepted |
| App: voice fallback, per-engine downloads, lookup timeout | `red-app-gradle.log` | 7 of 116 failed, against stubs of `VoiceChoice`, `VoiceAssets.availableVoices`, `Downloads.isActive` and the lookup timeout: an unknown or missing voice passed through unchanged, another engine's download counted, a slow backend held the lookup for 60 s |

The stubs were the pre-fix behaviour, restored in a copy of the final tree. The speech red log is from before the first merge (the app module's tests did not compile there for an unrelated reason, so the app red was re-run on the merged tree).

## Guard tests shown red by mutation

`mutation-gradle.log`: in a copy of the tree, `VoiceEngine.Default = Supertonic`, `voiceFor` borrowing another engine's voice, and an unchecked `bot["voice"] as JsonObject` turned 6 tests red (`VoiceEngineTest` "Kokoro is the default engine", `CallVoiceTest` x2, `ContractCodecVoiceTest` x3), then the real tree is green.

## Other

- `final-tests-oom-killed.log`: the first full-tests job (three modules in one Gradle run) was OOM-killed by the 2 GiB slot. Not a pass; the tests were re-run as separate jobs.
- `first-merge-head-1db046c/`: the same proofs on the first merge head, before `main` moved again.

## Not run

- Anything on the phone (the phone is Burooj's, asleep): the voice fallback on a real call, a Supertonic call and its 555 MB prompt, and how the voices sound (`proof: human`).
  Recipe for the fallback, on a debug build (revised by T-347). Two things the first recipe missed: a `proof_audio` call is a dry run that never speaks in Otto's voice, and every call first fetches any Kokoro voice that is missing (`SpeechModels.fetch` → `VoiceAssets.ensureKokoroVoices`), so a voice file taken away comes straight back on a phone that is online. Nothing is deleted either way.
  1. Start a call **without** `proof_audio`, push-to-talk so the microphone stays closed, naming a voice Radio doesn't have: `adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto --es voice am_not_here --ez hands_free false`. `VoiceChoice.resolve` treats an unknown name exactly as it treats a missing file.
  2. Make the call speak in the bot's voice with the speech probe (phone locked, media volume 0): `adb shell am startservice -n dev.burooj.cockpitradio/.calling.CallProbeService --es tag fallback --ei replies 1 --ei warmup 0`.
  3. Check that `files/probe/fallback.jsonl` has one reply spoken, and that `RadioVoiceFront` logs `voice 'am_not_here' isn't available here` once. Then end the call.
  4. Only if the real file must be the one missing: set it aside with `mv`, never `rm` (`adb shell run-as dev.burooj.cockpitradio mv files/models/voices/am_michael.bin files/models/voices/am_michael.bin.off`), with the voice host unreachable from the phone so the call can't fetch it again; run steps 1 to 3 with `--es voice am_michael`; then put it back with the reverse `mv`.
- The screen-on benchmark (needs the screen and Burooj).
- A release build: the benchmark's absence from release relies on the source-set layout, as Opus noted.
