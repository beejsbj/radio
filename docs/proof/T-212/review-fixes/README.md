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
  Recipe for the fallback: on a debug build, `adb shell run-as dev.burooj.cockpitradio rm files/models/voices/am_michael.bin`, start a call with Otto, and check the reply is spoken (in the default voice) and `RadioVoiceFront` logs `voice 'am_michael' isn't available here` once.
- The screen-on benchmark (needs the screen and Burooj).
- A release build: the benchmark's absence from release relies on the source-set layout, as Opus noted.
