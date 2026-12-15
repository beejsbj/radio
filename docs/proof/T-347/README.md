# T-347: device-proof tooling fixes, proof

These are fixes to the tooling from the 2026-12-15 phone session, where most voice-speed recipes came out inconclusive
because of the tools rather than the app. Everything here ran on the Mac only, with no phone. Each fix's proof is a
unit test, a script test against a stand-in `adb`, a dry run, or shellcheck. The script tests run on the Mac's bash
3.2; the scripts themselves run on bjslab under bash 5.2.

| Item | What changed | Proof | Red before |
|---|---|---|---|
| 1. Own-voice gate vs synthetic speech | `--ez proof_skip_own_voice true` skips the gate, but only on a debug build's `proof_audio` call. `CallService.Proof.of` decides. A call on the real microphone keeps the gate, whatever its intent says. Each use logs a warning. The turn-latency proof and T-214's marker recipe pass the extra | `ProofOwnVoiceTest`: the skip works on a debug `proof_audio` call; a microphone call keeps the gate; a release build keeps it; no skip unless asked; the assist, tile and lock-screen entries pass no proof extra; the debug service is reachable from outside only with DUMP (a shell has it, an app can't); the release manifest doesn't export the service | Switch-offs below |
| 2. `cue-latency-proof.sh` serial | Defaults to `tools/local-config.sh radio.adbSerial`, as every other proof script does | The diff | — |
| 3. Cue files counted as audio | `private-files.sh` allows `^files/cues/[^/]+\.wav$`, and only that | `test-private-files.sh`: a cue passes; a cue one folder deeper, an `.mp3`, a `.WAV`, one under `cache/cues`, and one under `files/notcues` all fail | 2 failed on main |
| 4. The T-212 fallback recipe | Nothing is deleted. The recipe names a voice Radio doesn't have, on a real push-to-talk call, and makes it speak with the speech probe. The real-file case uses `mv`, then `mv` back, with the voice host unreachable: every call first fetches missing Kokoro voices again | Read against `SpeechModels.fetch`, `VoiceAssets.ensureKokoroVoices` and `VoiceChoice.resolve` | — |
| 5. The bake-off's wait | Capped by `BAKEOFF_MAX_WAIT_S` (3600 s; exit 6). INT, TERM and HUP stop the run at once (exit 130) and leave no process behind: the log's `tee` is the script's own, fed through a FIFO it closes | `test-bakeoff-locked-proof.sh`: the cap; Ctrl-C to the group; TERM to the script alone. Then shellcheck | 6 failed on main; a TERM left 3 processes (the subshell, `tee`, `sleep`) |
| 6. Battery Saver | `phone-checks.sh` `check_battery_saver`: the probe, the bake-off and turn latency stop (exit 7) before touching anything when `low_power` is 1 or can't be read. `BATTERY_SAVER_OK=yes` runs anyway and marks the timings as not comparable | `test-phone-checks.sh` (the check, and turn latency on its stand-in), plus cases in the probe and bake-off tests | Probe: 6 failed. Turn latency: 4 failed |
| 7. The microphone record | The probe greps `dumpsys audio` **on the phone**, passing only lines that name Radio's package or uid. Another app's session never leaves the phone. Without the uid, nothing is read. The T-220 and T-293 counts also run on the phone now | `test-locked-speech-probe.sh` runs the phone's line against a stand-in dump that includes a messenger's call and a look-alike uid | 2 failed on the previous probe |
| 8. `ab-run.sh` charging | `check_charging`: no power source on, the battery at or under 50% (`MIN_BATTERY`), or a battery that can't be read stops the run with exit 10, before it touches the phone | `test-ab-guards.sh`, 4 new cases | 7 failed on main |
| 9. The T-282/T-284 recipes | The log is dumped by Radio's process id (`logcat --pid`), so the criterion counts every one of Radio's lines, under any tag. The positive control is the call's own speech event: `RadioTurnTiming` `turn-end … chars=N`, N > 0, logged on dry runs too | Every count command run on a synthetic sample log | — |

## Item 1's switch-offs

All three ran in one Mac build lock, against `ProofOwnVoiceTest`, and all three went red:

- **M1:** a microphone call may skip (`files != null` dropped). Red: "a call on the real microphone keeps the gate, whatever the extra says".
- **M2:** a release build may skip (`debug &&` dropped). Red: "a release build keeps the gate, even for a proof_audio call".
- **M3:** the voice print is kept on a skip (`ownVoice` returns the print). Red: "a debug proof_audio call asked to skip the gate runs without the voice print".

Before the fix, the test didn't compile: `CallService.Proof.of` didn't exist yet.

## Not run

- **Any phone run.** Whether the skip makes T-213's utterances into turns on the enrolled phone is for the next device session.
- **A release APK.** The release side is proved by `Proof.of(debug = false)` and by the main manifest leaving the service unexported. `CallService` reads the extra only under `BuildConfig.DEBUG`. No release build was assembled and inspected.
- **One untested line.** `begin()` passing `proof.ownVoice(print)` to `CallRuntime` has no test: no unit test builds a real runtime. `shortcut: one call site, upgrade with a runtime-level test if a CallRuntime harness lands.`
