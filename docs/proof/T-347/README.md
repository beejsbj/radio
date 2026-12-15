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
| 5. The bake-off's wait | Capped by `BAKEOFF_MAX_WAIT_S` (3600 s; exit 6). INT, TERM and HUP stop the run (exit 130) and leave no process behind: the log's `tee` is the script's own, fed through a FIFO it closes. In the wait the stop is immediate; a TERM or HUP to the script alone during `adb install` or the results pull takes effect when that command ends. **Round 1:** every exit after it changed the phone stops the benchmark service and puts the media volume back to what it found. **Round 2:** SIGPIPE is ignored and a HUP to the whole group runs the same cleanup, so a closed terminal or SSH session can't skip it; the log file stays whole when nobody reads the terminal; every stop brings the results so far back; the volume is read again and the log says if it isn't back; each cleanup `adb` call has a time limit (`bounded` in `phone-checks.sh`: 10 s, 120 s for the results). Only a SIGKILL skips the cleanup, as the header says | `test-bakeoff-locked-proof.sh`: the cap; Ctrl-C to the group; TERM to the script alone; on each, and on a finished run, the volume back and the benchmark stopped. Round 2: HUP to the group, and a reader that goes away during the wait; on each, exit 130 or 6, the volume back, the benchmark stopped, the results back. Then shellcheck | 6 failed on main; a TERM left 3 processes (the subshell, `tee`, `sleep`). Round 1: 9 failed on the item-5 version (volume left at 0, no stop). Round 2: 10 of the new checks failed on 80eee7d (exit 141 in both cases, the volume left at 0, nothing brought back) |
| 6. Battery Saver | `phone-checks.sh` `check_battery_saver`: the probe, the bake-off and turn latency stop (exit 7) before touching anything when `low_power` is 1 or can't be read. `BATTERY_SAVER_OK=yes` runs anyway and marks the timings as not comparable | `test-phone-checks.sh` (the check, and turn latency on its stand-in), plus cases in the probe and bake-off tests | Probe: 6 failed. Turn latency: 4 failed |
| 7. The microphone record | The probe greps `dumpsys audio` **on the phone**, passing only lines that name Radio's package or uid. Another app's session never leaves the phone. Without the uid, nothing is read. The T-220 and T-293 counts also run on the phone now | `test-locked-speech-probe.sh` runs the phone's line against a stand-in dump that includes a messenger's call and a look-alike uid | 2 failed on the previous probe |
| 8. `ab-run.sh` charging | `check_charging`: no power source on, the battery at or under 50% (`MIN_BATTERY`), or a battery that can't be read stops the run with exit 10, before it touches the phone. **Round 1:** a `MIN_BATTERY` that isn't a whole number fails too, and `ab-run.sh` checks Battery Saver itself (exit 7), so the run isn't called "not an A/B" (exit 8) when the probe stops inside it | `test-ab-guards.sh`, 4 new cases; round 1, 5 more | 7 failed on main; round 1, 5 failed on the item-8 version |
| 9. The T-282/T-284 recipes | The log is dumped by Radio's process id (`logcat --pid`), so the criterion counts every one of Radio's lines, under any tag. The positive control is the call's own speech event: `RadioTurnTiming` `turn-end … chars=N`, N > 0, logged on dry runs too | Every count command run on a synthetic sample log | — |

## Round 1 (PR #50: Opus and Sonnet, both READY at bc49142)

- **Nothing of another app's leaves the phone (Opus 1, 2).** Opus showed the item-7 filter could move to bjslab with every test still green. Now `app/proof/stand-in-phone.sh` is the tests' phone: a messenger records, crashes and is on the battery allowlist, and everything the phone gives back is written down. `test-locked-speech-probe.sh` runs a whole probe and checks that none of the messenger's lines crossed `adb`, with Radio's own lines as the control. The other reads that brought every app's data to bjslab are filtered on the phone too:
  - `logcat … AndroidRuntime` in the probe, the bake-off, turn latency and the call-locked proof. `radio_log` in `phone-checks.sh` keeps Radio's tags, and keeps AndroidRuntime only for a process that was Radio's: its crash's own "Process: <package>, PID: <pid>" line names it.
  - `dumpsys deviceidle whitelist` and `dumpsys activity oom` in the probe.
  - `test-phone-checks.sh` tests `radio_log`, and fails if any proof script reads either of those on bjslab again.
- **The mic record's "none" (Sonnet 2).** It means the recording record was read and holds nothing of Radio's. A dump that fails, or one without the record (a changed format), says so instead, and only that marker word leaves the phone.
- **Merge danger (Opus 3).** The phone runs a debug build day to day, so what keeps the skip safe is that a call without the gate plays files and is a dry run. `Proof` now carries `dryRun` itself (`files != null`), and `begin()` takes it from there. `ProofOwnVoiceTest` builds a `Proof` every way it can be built and checks that each one that skips the gate reads files and is a dry run. `CardAnswersTest` checks that a dry run answers no card.
- **The bake-off's cleanup (Sonnet 1, Opus 4)** and **`ab-run.sh` (Sonnet 3, 4)**: see items 5 and 8.

## Round 2 (PR #50: Opus NOT READY at 80eee7d, Sonnet READY)

- **The bake-off's cleanup under a closed terminal (Opus's blocker).** See item 5.
- **`radio_log`.** A crash counts as Radio's only by its own `Process: <package>, PID: <pid>` line, the message's whole text, so a crash whose text quotes Radio's line stays on the phone. When another package's `Process:` line names a pid that was Radio's, that pid is no longer Radio's. The filter runs on the phone in one quoted command; it gave the same lines under dash, ksh, bash and zsh (the phone's shell is mksh).
- **The egress checks are allowlists.** `stand_in_foreign` in `stand-in-phone.sh` passes only Radio's exact lines from the stand-in log and dumps, and the phone's own state values the scripts read (keyguard, wakefulness, power sources, level, temperature, status, thermal status, a count). Anything else that crosses `adb` fails the test, whoever's it is.
- **Every whole-phone dump is filtered on the phone:** window, power, connectivity, activity activities, jobscheduler, thermalservice and battery, in every proof script. The jobscheduler read now passes only lines that name Radio's package; the job's state lines that used to follow them are left on the phone.
- **The guard in `test-phone-checks.sh`.** Every line of a proof script that runs `dumpsys` or `logcat` through `adb` must take one of four shapes: `logcat -c`; `logcat` with `-s` and Radio's tags, without `AndroidRuntime` or `*:`; `dumpsys package`, `activity services` or `activity processes` for Radio's package only; or a quoted command whose filter runs on the phone. The guard is tested on 14 lines that must fail it and 8 that must pass. It fails when it finds no scripts, as outside a git checkout. What it can't see: a command built in a variable first (`shell "$cmd"`); no proof script does that today.
- **What a dry run sends (Merge danger).** Round 1 said a dry run sends nothing. That was wrong. A dry run sends no turn to a bot, follows no bot, stops no bot turn, starts no live mode and answers no card. But it still asks the judge when the engine does (`AskJudge` isn't gated on `dryRun`), and that sends the heard text to the plugin on bjslab, and on to the judge chain's providers when `judge_chain` is set. The chain is off by default; then the plugin answers that it has no judge, once per call. In a dry run the heard text is the transcript of synthetic speech files, never the microphone, so nothing of Burooj's reaches the judge. The judge is unchanged in this PR. A dry run also sends feedback when started with `--ez proof_feedback true` (debug builds).
- **The `shortcut:` markers** now sit in the code too, at `begin()`'s `dryRun` and `ownVoice` arguments and at `sendVoiceTurn`'s dry-run return.

### Round 2's switch-offs

Each ran against the script tests on the Mac. All went red:

| | Switch-off | Red |
|---|---|---|
| M14 | `radio_log` matches Radio's `Process:` line anywhere in a crash's text | 2 checks (the sibling's crash crossed `adb`) |
| M15 | `radio_log` ignores another package's `Process:` line for a pid that was Radio's | 2 checks (the messenger's crash in the reused pid crossed) |
| M16 | the probe's battery read filtered on bjslab (no messenger line in it) | 4 allowlist checks; the old messenger-only check stayed green |
| M17 | the bake-off's window read filtered on bjslab | the bake-off's allowlist check |
| M18 | background-send's jobscheduler read whole, `grep -A3` on bjslab | the guard |
| M19 | turn latency reads `logcat -d -v time` whole and greps for Radio and AndroidRuntime on bjslab (Opus's mutation C) | the guard |
| M20 | the call-locked proof reads `logcat -d -v time "*:W"` | the guard |
| M21 | the probe's thermal dump quoted but unfiltered | the guard |

## Item 1's switch-offs

All three ran in one Mac build lock, against `ProofOwnVoiceTest`, and all three went red:

- **M1:** a microphone call may skip (`files != null` dropped). Red: "a call on the real microphone keeps the gate, whatever the extra says".
- **M2:** a release build may skip (`debug &&` dropped). Red: "a release build keeps the gate, even for a proof_audio call".
- **M3:** the voice print is kept on a skip (`ownVoice` returns the print). Red: "a debug proof_audio call asked to skip the gate runs without the voice print".

Before the fix, the test didn't compile: `CallService.Proof.of` didn't exist yet.

## Not run

- **Any phone run.** Whether the skip makes T-213's utterances into turns on the enrolled phone is for the next device session.
- **A release APK.** The release side is proved by `Proof.of(debug = false)` and by the main manifest leaving the service unexported. `CallService` reads the extra only under `BuildConfig.DEBUG`. No release build was assembled and inspected.
- **Untested lines.** These have no test, because no unit test builds a real runtime:
  - `begin()` passing `proof.ownVoice(print)` and `proof.dryRun` to `CallRuntime`;
  - `CallRuntime.sendVoiceTurn` returning early on a dry run.

  `shortcut: two call sites and one early return; upgrade with a runtime-level test when a CallRuntime harness exists.` The same marker sits in the code at each of the three lines (`CallService.kt`, `CallRuntime.kt`).
- **Whether `low_power` is Samsung's Battery Saver toggle,** checked once with it on and off. This is for the first device session, in a follow-up ticket.
- **A release merged-manifest test.** The follow-up ticket also covers this.
