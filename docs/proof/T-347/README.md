# T-347: device-proof tooling fixes, proof

These are fixes to the tooling from the 2026-12-15 phone session, where most voice-speed recipes came out inconclusive
because of the tools rather than the app. Everything here ran on the Mac only, with no phone. Each fix's proof is a
unit test, a script test against a stand-in `adb`, a dry run, or shellcheck. The script tests run on the Mac's bash
3.2; the scripts themselves run on bjslab under bash 5.2, where the bake-off test also passes (round 4).

| Item | What changed | Proof | Red before |
|---|---|---|---|
| 1. Own-voice gate vs synthetic speech | `--ez proof_skip_own_voice true` skips the gate, but only on a debug build's `proof_audio` call. `CallService.Proof.of` decides. A call on the real microphone keeps the gate, whatever its intent says. Each use logs a warning. The turn-latency proof and T-214's marker recipe pass the extra | `ProofOwnVoiceTest`: the skip works on a debug `proof_audio` call; a microphone call keeps the gate; a release build keeps it; no skip unless asked; the assist, tile and lock-screen entries pass no proof extra; the debug service is reachable from outside only with DUMP (a shell has it, an app can't); the release manifest doesn't export the service | Switch-offs below |
| 2. `cue-latency-proof.sh` serial | Defaults to `tools/local-config.sh radio.adbSerial`, as every other proof script does | The diff | — |
| 3. Cue files counted as audio | `private-files.sh` allows `^files/cues/[^/]+\.wav$`, and only that | `test-private-files.sh`: a cue passes; a cue one folder deeper, an `.mp3`, a `.WAV`, one under `cache/cues`, and one under `files/notcues` all fail | 2 failed on main |
| 4. The T-212 fallback recipe | Nothing is deleted. The recipe names a voice Radio doesn't have, on a real push-to-talk call, and makes it speak with the speech probe. The real-file case uses `mv`, then `mv` back, with the voice host unreachable: every call first fetches missing Kokoro voices again | Read against `SpeechModels.fetch`, `VoiceAssets.ensureKokoroVoices` and `VoiceChoice.resolve` | — |
| 5. The bake-off's wait and cleanup | Capped by `BAKEOFF_MAX_WAIT_S` (3600 s; exit 6). INT, TERM and HUP stop the run (exit 130) and leave no process behind: the log's `tee` is the script's own, fed through a FIFO it closes. SIGPIPE is ignored, so a closed terminal or SSH session can't end the run before its cleanup. On every exit after it changed the phone, the cleanup stops the benchmark service, puts the media volume back and reads it again, checks the service is gone, and brings the results so far back. Every `adb` call the run makes has a time limit (`bounded` in `phone-checks.sh`: 10 s, 120 s for the results, 300 s for the install), the wait's status poll included, so the wait ends at its cap even when a poll never answers; a limit fires within its time plus 1 s (a `SECONDS` deadline), and then that `adb` and everything it started get TERM, then KILL. A stop ends whatever `bounded` is running and every other child of the script before the cleanup, and the cleanup never `wait`s on the log's `tee` (it ends only when every writer has closed the FIFO): it gives `tee` 5 s, then kills it and its forwarder. The run starts the `adb` server itself with its files closed, so a server it starts never holds the phone lock (and the usage line says `flock -o`). The cleanup traps the signals with `:`, not `''`, because an ignored signal stays ignored in every child. Results that didn't come back stay on the phone: the log says where, with the command to fetch them, `OUT_DIR/PULL-CUT-OFF` marks what did arrive as incomplete, and the next run moves them aside (`files/bench-kept-<time>`) instead of clearing them, and gives the command to fetch them from there. It keeps a folder on the run's own marker (`.started`, written when the benchmark starts, with no `.pulled`), not on `results.json`, which the benchmark writes only after its last round. Kept folders stay until someone removes them. A finished run whose results didn't come back exits 8. A run that hit the cap leaves the pull to the cleanup, after the stop, so it never takes and marks fetched a copy the benchmark is still writing to. Only a SIGKILL skips the cleanup, as the header says | `test-bakeoff-locked-proof.sh`: a finished run; the cap; Ctrl-C to the group; TERM to the script alone; HUP to the group; a reader that goes away during the wait. Then an `adb` that never answers (with a child of its own) on the stop, the check that the service is gone, the volume restore (an `adb` that ignores TERM), and the pull after a HUP and at the end of a finished run: each ends within its caps with the header's exit code, leaves no `adb` running and nothing holding the lock (fd 9, as `flock`'s); then the next run keeps the results. Then a status poll that never answers, with a 5 s wait cap; a run stopped mid-benchmark (no `results.json` yet) whose pull is cut, and the next run, which must keep its samples; TERM, a HUP to the group and Ctrl-C to the group during the run's own stalled pull; a TERM while a child of that pull, outside its tree, holds the log; and an `adb` server the run starts, which must not hold the lock. Then shellcheck | 6 failed on main; a TERM left 3 processes (the subshell, `tee`, `sleep`). 9 failed on the item-5 version (volume left at 0, no stop). 10 failed on 80eee7d (exit 141, volume at 0, nothing brought back). On 660d03af, 29 failed: each hung-adb run hung until the test killed it at 40 s, with the volume left at 0 and the lock held by the script, its `adb` and the `adb`'s child. On b3f873a6, 25 failed: the stalled poll and each signal on the stalled pull hung until the test killed the run, and the next run deleted the stopped run's samples; with the fake server fixed to start, the server held the lock |
| 6. Battery Saver | `phone-checks.sh` `check_battery_saver`: the probe, the bake-off and turn latency stop (exit 7) before touching anything when `low_power` is 1 or can't be read. `BATTERY_SAVER_OK=yes` runs anyway and marks the timings as not comparable | `test-phone-checks.sh` (the check, and turn latency on its stand-in), plus cases in the probe and bake-off tests | Probe: 6 failed. Turn latency: 4 failed |
| 7. The microphone record | The probe greps `dumpsys audio` **on the phone**, passing only lines that name Radio's package or uid. Another app's session never leaves the phone. Without the uid, nothing is read. A read that failed on the phone, a dump without its recording record, and (round 4) a read adb lost each say so, rather than "none". The T-220 and T-293 counts also run on the phone now | `test-locked-speech-probe.sh` runs the phone's line against a stand-in dump that includes a messenger's call and a look-alike uid | 2 failed on the previous probe |
| 8. `ab-run.sh` charging | `check_charging`: no power source on, the battery at or under 50% (`MIN_BATTERY`), or a battery that can't be read stops the run with exit 10, before it touches the phone. **Round 1:** a `MIN_BATTERY` that isn't a whole number fails too, and `ab-run.sh` checks Battery Saver itself (exit 7), so the run isn't called "not an A/B" (exit 8) when the probe stops inside it | `test-ab-guards.sh`, 4 new cases; round 1, 5 more | 7 failed on main; round 1, 5 failed on the item-8 version |
| 9. The T-282/T-284 recipes | The log is dumped by Radio's process id (`logcat --pid`), so the criterion counts every one of Radio's lines, under any tag. The positive control is the call's own speech event: `RadioTurnTiming` `turn-end … chars=N`, N > 0, logged on dry runs too | Every count command run on a synthetic sample log | — |

## What may leave the phone

What each review round changed is in the PR's body and round comments; this is what holds now.

- **The tests' phone.** `app/proof/stand-in-phone.sh` stands in for a phone where a messenger records, has crashed, is on the battery allowlist and holds a window and a wake lock. It writes down everything the phone gives back, and `stand_in_foreign` passes only Radio's exact lines and the phone's own state values (an allowlist). The probe's, the bake-off's and `radio_log`'s tests fail if anything else crosses `adb`.
- **`radio_log`** (`phone-checks.sh`) reads Radio's tags, and AndroidRuntime only for a process that was Radio's, filtered on the phone in one quoted command (the same lines under dash, ksh, bash and zsh; the phone's shell is mksh). A pid counts as Radio's only from a `Process: <Radio's package>, PID: <pid>` line, the whole message, directly after that pid's `FATAL EXCEPTION` line; any other line there drops the pid. So another app's crash that quotes Radio's line, in its message or in a later line of its trace, stays on the phone, and so does a crash in a pid Android reused.
- **Every whole-phone dump is filtered on the phone:** window, power, connectivity, activity activities, jobscheduler, thermalservice and battery, in every proof script.
- **The guard** in `test-phone-checks.sh` is a tripwire for the common shapes, not a proof. It joins continuation lines, and each line that runs `dumpsys`, `logcat`, `bugreport`, `ps`, `pm list`, `content query` or `cmd notification` through `adb` (written any way: `"${adb[@]}"`, `adb -s`, `$ADB`) must take one of these shapes: `logcat -c`; `logcat -s` with Radio's tags only; `dumpsys package`, `activity services` or `activity processes` for Radio's package alone; or a quoted on-phone command (`sh -c` too) in which every read is piped to `grep` (not an inverted one: `-v`, `-iv`, `--invert-match`) before the next command, and that `grep` counts (`-c`), prints only what matched (`-o`), names Radio, or reads the phone's own state (window, power, battery, thermalservice, connectivity); or handed to a `case`. `logcat` counts as a word up to any character that can't be in a name (`shell "logcat"`, `logcat>file`). It is tested on 34 lines that must fail it, one per shape, and 12 that must pass; it fails when it finds no scripts, as outside a git checkout. What it can't see: a command built in a variable first (`shell "$cmd"`), a script pushed to the phone and run there, a `grep` that keeps everything (`grep .`), a read through `run-as`, `adb pull`, and any read not named above. No proof script does those today.

## Switch-offs

Each ran against the script tests on the Mac, and each went red. M4 to M13 are in the PR body.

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
| M22 | the cleanup's trap back to `''` | the hung stop's `adb` never got the TERM (KILL still ended it) |
| M23 | `bounded` without the KILL | 5 checks: an `adb` that ignores TERM hung the run with the lock held |
| M24 | the check that the service is gone, unbounded | 5 checks: the run hung on it |
| M25 | `bounded` stops its own child only, not the tree | 12 checks: `adb` and its child left running and holding the lock |
| M26 | no "fetched" mark on results that came back | the next run's check |
| M27 | the next run clears results that never came back | 2 checks |
| M28 | the results pull unbounded | 9 checks |
| M29 | `radio_log` takes Radio's `Process:` line anywhere after a `FATAL EXCEPTION` (the round-2 rule) | 2 checks (a notes app's trace crossed `adb`) |
| M30 | the round-2 guard | 11 of the 12 new guard rows passed it |
| M31 | the wait's status poll unbounded | 7 checks: the stalled poll hung the run past its cap, with the volume at 0 and the lock held |
| M32 | the next run keeps a folder on `results.json`, not on `.started` | 2 checks: the next run deleted the stopped run's samples |
| M33 | `end_log` `wait`s on `tee` again | 5 checks: with a pull's child outside the tree holding the log, the cleanup never started |
| M34 | no `stop_work` before the cleanup | 7 checks: the stalled pull's `adb` and its child left running and holding the lock, after TERM, HUP and Ctrl-C |
| M35 | the `adb` server started with the run's files open | 1 check: the server held the lock |
| M36 | the round-3 guard | all 8 new guard rows passed it |
| M37 | `bounded` lets its command take INT | on bjslab's bash 5, 3 checks: a Ctrl-C killed the stalled `adb` and left its child under pid 1 holding the lock. Green on the Mac, where bash 3.2 ignores INT in a background job anyway |

### Item 1's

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
