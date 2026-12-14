# T-237 (code part): the per-reply gap counter, and PR #8's nine non-blocking findings

The device run of ten long replies, on Kokoro and Supertonic, screen on and locked, is **`not run: no ADB (phone off Wi-Fi)`**. Its recipe and the empty table are in `docs/research/2026-12-14-reply-gaps.md`. No voice, buffer or tuning default was changed.

## The counter

`SpokenTiming` gains `gaps` and `gapMs`, counted by `GapCounter` from when each chunk arrives and how long it plays; the platform's `underruns` stays. Tests, red first:

- `GapCounterTest` (5): a stub that counted nothing failed the three tests that expect gaps.
- `VoiceFrontGapTest`: gaps and gap time reported by a reply on a scripted pipeline and a fake clock (red: 0 gaps); a smooth reply reads 0.

## The nine findings (Sonnet 1-6, Hydrogen 1-3; the review's "first audio" finding is both reviewers')

| Finding | Result | Test (red because…) |
|---|---|---|
| Sonnet 1: nothing frees the primer's track if `pause()` doesn't wake a blocked `write()` | fixed: a backstop releases the track from outside 500 ms after `close()`, once (a shared daemon timer; the writer and the backstop share one `release`) | `OutputPrimerTest` "a track whose blocked write never wakes is released anyway, by a backstop": not released within 3 s |
| Sonnet 2: `underrunCount` read after the drain counted the end of the stream | fixed: read when rendering ends (and in the `finally` only for a reply cut short); a smooth reply reads 0 (stated in the research note) | `VoiceFrontGapTest` "the platform's underrun count is read when rendering ends…": read 1, expected 0 |
| Sonnet 3: `locked-speech-probe.sh` put the volume back before ending the call on an abnormal exit | fixed: `restore()` ends the call first (unless the normal path already did) | `app/proof/test-locked-speech-probe.sh` (stand-in `adb`): the old script (log path only substituted) put the volume back and never ended the call; the new one ends it first |
| Sonnet 4 / Hydrogen 1: first audio stamped even if the first write failed | fixed: stamped only when `written >= 0` | `VoiceFrontGapTest` "a reply whose first write fails reports no first audio": `firstAudioMs` was 0 |
| Sonnet 5: the note still said the microphone was never opened in sessions 1 and 2 | fixed: it says only what was known (Radio never opened it itself; no record was taken) | doc only |
| Sonnet 6: `openPrimer()` built an `AudioTrack` while holding `primerLock` | fixed: built outside the lock, installed under it, closed at once if the reply was stopped meanwhile | `VoiceFrontGapTest` "a stop doesn't wait for a primer that is still being built": `stopPlayback` blocked |
| Hydrogen 2: `CallProbeService` checked `unsafe()` only before each reply and during one, not in its waits | fixed: `waitWhileSafe` polls every 500 ms through the 8 s start delay and the 3 s gaps | `SafeWaitTest` (4); red with the check removed (all three of the timing tests) |
| Hydrogen 3: `OutputPrimerTest` didn't assert zeroed PCM or the track's attributes | added: every written byte is 0, 960 bytes a write, and the track has the attributes it was given | `OutputPrimerTest` "the primer writes only zeros…": red with the buffer filled with 1s (shown by changing it) |
| Hydrogen 4 (the review's last line): `ProbeReplies` could be replaced by `BenchmarkReplies` | done: `ProbeReplies` removed (checked identical first), the probe uses `BenchmarkReplies`; the shortcut marker went with it | compiled by `assembleDebug` |

Also: `locked-speech-probe.sh` takes `CALL_ENGINE=kokoro|supertonic` so the owed run can use Supertonic, and `PHONE_SETTINGS_LOG` for its log path (so the test can run off bjslab); `probe-table.py` prints `gaps per reply (count/ms)`.

## Proof (final commit)

- `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: BUILD SUCCESSFUL (app 574 tests, call 142, speech 15; 0 failures; round 3 head, merged with main at c8cf689).
- `assembleDebug` (its own run): BUILD SUCCESSFUL.
- `app/proof/test-locked-speech-probe.sh`: all passed. `bash -n` clean. `probe-table.py` still reproduces the T-231 tables.
- Phone: not run (no ADB, phone off Wi-Fi).

## PR #36 round 2 (Opus review 6323538500, Haiku review 6323558635)

- **Blocker, `locked-speech-probe.sh` hung up a call it never started.** `restore()` sent END_CALL on every exit, including the "phone not locked" one. It now ends only a call this run started (`call_started`, set in `start_call`). `test-locked-speech-probe.sh` has four early-exit cases (unlocked phone, no INSTALL_OK, volume that won't go to 0, failed install), each asserting no END_CALL and no START_CALL. Red on 0aef9a1: all four sent END_CALL (4 failed); green now.
- **`GapCounter`'s clock** starts when the first chunk has been written to the track, not when the renderer made it. `VoiceFrontGapTest` "a track that takes time to make is not counted as a gap" (red before: 1 gap, 100 ms of it the track build; now 0).
- **Primer tests' timing:** the "close never releases while a write runs" test now gives the primer a backstop too far off to fire (`releaseBackstopMs`), and the "released once" test waits on `writerLeft` instead of sleeping. Not red-first: they remove flakes, they don't add behaviour.
- **Research note:** back-pressure and the thread the chunk callback runs on (not verified; the native source isn't here), with a one-reply check for the phone, and the device step for releasing a track under a blocked write. Nothing in code.

## PR #36 round 3 (Opus review 6324449130, Haiku review 6324378503)

- **Blocker: the gap clock started after the first `write()` returned.** The track's buffer is smaller than a chunk, so the first write blocks while its chunk plays; counting from its return ran the model of playback late by up to a chunk and hid shorter gaps. The clock is now read just before the first write (after the track is built, which keeps round 2's point). `VoiceFrontGapTest` "a first write that blocks while its chunk plays does not hide a stall after it" (a first write that blocks 1,700 ms, then a 500 ms stall: 1 gap of 500 ms; red on 6b8df33: 0 gaps). Round 2's 600 ms track-build test stays green.
- **`first_audio_ms` has the same bias**, and is read at the same moment now. Test "first audio is when the speaker got the first chunk, not when the blocked write returned" (red on 6b8df33: 1,700). Earlier tables (T-231) stamped it when the chunk arrived from the engine, before the track was built, so numbers from this stamp come out slightly **later** than those, not earlier (the research note says so). It excludes the device's output latency.
- **Probe, whole-pipeline interrupt (Opus 3).** The cleanup now runs in a subshell that ignores SIGPIPE, so a dead `tee` can't kill it before it ends the call and puts the volume back. Set inside the subshell: macOS's bash 3.2 (where the test runs) doesn't keep a disposition set before exiting on a signal. `test-locked-speech-probe.sh` signals the whole process group after killing tee. Red on 6b8df33: call not ended, volume left at 0.
- **Probe, a call that was already running (Haiku 2).** Before it touches anything, the probe asks Android for CallService's service record (present for as long as a call is) and stops, changing nothing, if there is one. Test case "a call that is already running"; red on 6b8df33: it started a call and ended it.
- Nits: the redundant `releaseBackstopMs` default and the long doc line.

## PR #36 round 4 (Opus review 6324737885, Haiku review 6324719128)

- **Blocker: the probe's "call already running" check failed open.** It matched inside a pipe, so a `dumpsys` that failed or printed nothing read as "no call", and under `pipefail` a match that made `grep -q` exit early could kill `adb` with 141 and read as "no call" too; either way the run's `END_CALL` would hang up Burooj's live call. Now the whole dump is read into a variable first; unless the command succeeded **and** the output has the dump's own header (`ACTIVITY MANAGER SERVICES`) the probe stops with "could not tell whether a call is running" (exit 5), touching nothing. The match is on the record's full name (`cockpitradio/.calling.CallService}`), so a prefix can't match. Tests in `test-locked-speech-probe.sh`, each asserting no START_CALL, no END_CALL and the volume untouched: dump fails, dump empty, dump without a header, and a call named before a long dump (the pipefail case, whose stand-in ends with SIGPIPE as a real adb does).
- **The whole-pipeline test is red on bash 5.2 too (Opus 2).** Its `python3` wrapper now puts SIGPIPE back to its default; before, the old cleanup ran to the end under bash 5.2 and the test passed on the bug.
- **Notes (Opus 3, Haiku 2-3).** T-231's tables stamped first audio when the chunk arrived from the engine, so numbers from the new stamp come out slightly **later**, not earlier. Fixed here in this file, in `docs/research/2026-12-13-locked-speech-speed.md` (the definition at line 14, and the "as defined in these runs" paragraph), in `SpeechTuning.firstAudioMs`'s doc and in the comment at the write in `VoiceFront`, which now says "handed to the track" and that it leaves out the device's output latency.
- **`ps -g` (Opus 5):** the stand-in's tee-killing now selects the process group through `ps -A -o pid=,pgid=,comm=` and awk, which means the same on macOS and Linux (`ps -g` is a session on Linux).
- **The 123-character line (Haiku 4):** rewritten with the comment above it.
- **Record lifetime (Haiku 6):** marked `shortcut:` in the probe (superseded in round 5: the formats are read from AOSP source for Android 15 and later, which is what the phone runs), and an owed device proof: run the probe with a call running and with none, and see "already running" and then the normal start. `not run: no ADB (phone off Wi-Fi)`.

### Red evidence for round 4 (`test-locked-speech-probe.sh`)

| probe under test | shell | result |
|---|---|---|
| f0818c4 (round 3) | bash 3.2, Mac | 15 failed: all three broken-dump cases and the pipefail case (no START_CALL / no END_CALL / volume untouched) |
| f0818c4 | bash 5.2, bjslab (`cockpit resources run`) | 16 failed, the same cases |
| 6b8df33 (round 2) | bash 5.2, bjslab | 20 failed, including "the whole pipeline was cut": call not ended, volume left at 0 (so the SIGPIPE reset works) |
| this round | bash 3.2 Mac, bash 5.2 bjslab | all passed |

Round 4 final run (head merged with main at 5140f33): `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest` on the Mac lane: app 574, call 142, speech 15; 0 failures. `assembleDebug` (own run): BUILD SUCCESSFUL. `test-locked-speech-probe.sh`: all passed on bash 3.2 (Mac) and bash 5.2 (bjslab, through `cockpit resources run`). Phone: `not run: no ADB (phone off Wi-Fi)`.

## PR #36 round 5 (Opus review 6325296366, Haiku review 6325385982)

- **Blocker: the running-call match ended in a brace.** Since Android 15 the record line is `ServiceRecord{<hash> u0 <pkg>/.calling.CallService c:<caller>}`, so `CallService}` no longer matches it, and only the `intent={... cmp=...CallService}` line could catch a live call (the phone runs Android 17). The probe now matches the service's name, `cockpitradio/.calling.CallService`, followed by anything that is not a name character, so a longer name (`CallServiceHelper`) doesn't count. The stand-in `adb` prints the Android 15+ record (no intent line), the Android 14 record with its intent line, and a longer-named service. **Red on 478c8d4:** the Android 15 record case failed (a call was started and hung up).
- **(b) exact lines:** the "says a call is running" and "could not tell" checks use `grep -qx` on the whole line, because bash 3.2 echoes the probe's source into the output and a loose match found itself.
- **(c) a second look right before the first `start_call`** (Opus 3, Haiku 5): a call that begins after the first look, while the install and the volume are being handled, is found; nothing is started or hung up and the volume goes back. Test "a call that began after the first look". Red on 478c8d4: a call was started and hung up.
- **(d) a dump that prints its header and then exits non-zero** (Haiku 4) now has its own case; it stops with "could not tell".
- **(e) docs:** `2026-12-14-reply-gaps.md` said T-231's tables read first audio after the write returned (they stamped it when the chunk arrived from the engine; new numbers come out later). "Android 14" is now Android 15 and later / the phone's 17. The shortcut comment in the probe now says what is really relied on: the name catches a call and the header stops the probe if the dump isn't one.
- **(f) does `dumpsys activity services <pkg>` print the header when nothing matches?** Yes. In AOSP's `ActiveServices.ServiceDumper.dumpLocked` the first statement is `dumpHeaderLocked()`, which prints `ACTIVITY MANAGER SERVICES (dumpsys activity services)`, then the per-user services that match the package filter, then `  (nothing)` if none printed. So an idle phone passes the header check, and the probe doesn't stop on idle phones. Read from AOSP `main` (frameworks/base, `ActiveServices.java`, `ServiceDumper`; `ServiceRecord.toString`): not run on a phone. Kept the filtered command and the header check; the fixture prints `(nothing)` for the idle case. Owed device proof as before.

Tests: `test-locked-speech-probe.sh` on the Mac (bash 3.2) and on bjslab (bash 5.2) via `cockpit resources run`.

Round 5 final run (merged with main at c97d1e1): `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest` on the Mac lane: app 588, call 150, speech 15; 0 failures. `assembleDebug` (own run): BUILD SUCCESSFUL. `test-locked-speech-probe.sh`: all passed on bash 3.2 (Mac) and bash 5.2 (bjslab, via `cockpit resources run`); against the round-4 probe (478c8d4) 13 checks failed on both shells (the Android 15 record, the late call, the long dump). Phone: `not run: no ADB (phone off Wi-Fi)`.

## Restart-call's second look (Haiku 2 on PR #36, follow-up)

`restart-call` ends the probe's own call, waits 4 s and starts another. A call of Burooj's that began in that gap would have been started over, then hung up by the end of the run. The step now marks its own call ended (so the end of the run has none to hang up), looks again (`check_no_call_running`), and stops with "a Radio call is already running" if it finds one, leaving it alone. If the probe's own call is slow to go, that stops the run too: the safe side. `test-locked-speech-probe.sh` "a call that began while restarting": only the first START_CALL, only the probe's own END_CALL, volume put back, and the "already running" line. Red on 8ca3513's probe: 3 of 4 checks failed (2 starts, 2 ends, no message). Phone: `not run: no ADB (phone off Wi-Fi)`.
