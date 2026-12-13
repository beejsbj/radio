# T-213 proofs: hands-free turns

Branch `t-213-hands-free`, started from T-211's `t-211-push-to-talk` at `099f7f0`. It has been moved onto `main` twice, each time giving every commit a new SHA:

1. After T-207 (#3), T-211 (#5) and T-210 (#4) were squash-merged: `git rebase --onto origin/main 099f7f0`, onto `bdd2192`. The history before it is kept as `t-213-hands-free-stacked` (`9b914f2`); **SHAs in the sections from "Criterion 4" down, and in the logs named there, belong to it.**
2. After T-228 (#7) and T-232 (#10): `git rebase origin/main`, onto `4ea73ca`. The history before it is kept as `t-213-hands-free-rebase1` (`1f4657e`); **the section "After the first rebase" and its logs name SHAs from it** (`0f14356` and so on).

PR #12's two reviews asked for fixes, made on top of the second rebase ("Review fixes"). Both re-reviews of `137337d` asked for more: `origin/main` (`c472582`) was merged in, not rebased, as `7d16f0f`, and the fixes follow it ("Re-review fixes"). T-221 (#9) landed after that, so `origin/main` (`cd1aed6`) was merged again as `9c4ff73`. The delta checks of `1147c60` asked for a last round ("Delta-check fixes"). The code is final at `feaee9c`; later commits change only logs and documents.

Every log named here is in this folder. Before the reviews, tests and builds ran on bjslab through `cockpit resources run` (local slot); for the review round they ran on Burooj's Mac through `radio-mac-gradle`, with his OK. Phone runs 1 to 5 ran on bjslab over ADB under the phone lock, with the phone locked, on Wi-Fi and at media volume 0. From 14:03Z on 2026-12-13 the phone was Burooj's, and no proof touched it again.

## Criteria, at the final head

| # | Criterion | Proof | Result | Evidence |
|---|---|---|---|---|
| 1 | A mid-thought pause doesn't end the turn | Timeline `a mid-thought pause does not end the turn while the turn model says the speech is incomplete` | passed at `feaee9c` | red: `red-call-test.log` (86d6a4a); switch-off: `delta-switch-off.log`; green: `delta-final-tests.log` |
| 2 | "send now" ends the turn at once | Timeline `send now ends the turn at once, even while the turn model says the speech is incomplete`, with the spotter-only, phrase-on-its-own and late-spotter timelines beside it | passed at `feaee9c` | red: `red-call-test.log`, `red-late-command-test.log`, `review-red-call-test.log`, `rereview-red-call-test.log`, `delta-red-call-test.log`; switch-off and green as above |
| 2 | "hold on" keeps the turn open past a pause | Timeline `hold on keeps the turn open past a pause until Burooj carries on`, with the same kinds of timelines beside it | passed at `feaee9c` | as above |
| 3 | The pause slider ends the turn after the set pause | Timeline `with the pause slider the turn ends once the pause reaches the set length` | passed at `feaee9c` | as above |
| 4 | Median and p90, end of speech to end of turn, 20 utterances on the S23+ | `app/proof/turn-latency/turn-latency-proof.sh`, then `summarise.py` | passed on the code before the first rebase: median 1932 ms, p90 2239 ms (synthetic speech, APK `64ee810`). **Not run on this code: no ADB today (phone off Wi-Fi)**; earlier today, phone in use by Burooj. Recipe below | `turn-latency-proof-5.log`; `turn-latency-proof-6.log` (not run) |
| 4 | `proof: human`: Burooj takes five hands-free turns without being cut off mid-thought | Checklist below | not run: needs Burooj, and no ADB today to install the build | — |

## Delta-check fixes (PR #12), at `feaee9c`

Sonnet's delta check of `1147c60` found one blocker, in the proof tooling, and three smaller things. Hydrogen's found it ready, with three smaller things that overlap. `origin/main` (`93f2dce` by then) still merged without conflicts, so it was not merged again.

- **The spotter-hit table, per call** (Sonnet 1, blocking). The proof log holds two calls, and each call's clock starts at 0. `summarise.py` pooled both calls' pauses, so a 650 ms lag printed as 150 ms. It now times each hit within its own call's section of the log.
- **A hit placed by its own stretch** (Hydrogen 3). A hit that came before its own stretch's pause was timed against the pause before. The table now applies the engine's rule: 600 ms or more into the stretch being said, the hit is that stretch's and is timed against its end; otherwise it belongs to the stretch before.
- **Which stretch a hit belongs to, by time first** (Sonnet 2, Hydrogen 1). The engine places a hit by when it came before matching it to a trailing phrase that waits for the spotter. Before, a hit for "hold on" said on its own stripped the stretch before's "hold on" when the spotter beat the transcript ("tell Rose to the line"), and so did a hit well into the next stretch.
- **A later stretch ends the wait** (Hydrogen 2). Once a later stretch with speech has ended, the stretch before's phrase can't be confirmed any more, whatever that stretch said.
- **The pipeline freed on a cancelled load** (Sonnet 3). If the call ended while the hands-free models loaded, the speech pipeline built just before them leaked too, not only the models. A failure or a cancellation before the hand-over now frees the pipeline and whichever models were loaded. No unit test: it needs the native pipeline, which the JVM tests can't load. Release and debug builds compile.
- **Times only in release logs** (Sonnet 4). Release builds log a spotter hit as `keyword atMs=…`. Debug builds, which the proofs use, still name the command.

Proofs, on the Mac lane:

- **Red first:**
  - `delta-summarise-red.txt`: the two-call log, with the latency hit read as `150 | -`, not `650 | 150`.
  - `delta-summarise-red-2.txt`: a hit before its own pause, read as `1500 | 1000`, not `being said | -300 | -`.
  - `delta-red-call-test.log` and `-messages.txt` (`2a4d39a`): three new timelines failed, 44 tests, 3 failed. Each failed because "hold on" came off "tell Rose to hold on", and one also split into two turns.
- **Green:** `delta-summarise-green.txt`, 3 of 3. `delta-final-tests.log`: every off-phone proof at `feaee9c` with `--rerun-tasks`: `:call:test` 44 of 44 (30 hands-free, 14 push-to-talk), app unit tests 205 in 29 classes, none failed, `assembleDebug` built.
- **Switch-offs:** `delta-switch-off.log`: all 17 breaks went red, and the suite was green before and after (44 of 44). The one for a phrase said on its own is replaced by two: a later stretch leaves the phrase waiting, and a hit is matched before it is placed.

## Re-review fixes (PR #12), at `2201f02`, then `main` merged again at `9c4ff73`

Both re-reviews of `137337d` (Sonnet, Hydrogen) said not ready. Sonnet's point 7 is Burooj's to decide and is left as it was.

**The merge** (Hydrogen 1). `git merge origin/main` at `c472582`, as `7d16f0f`; no rebase, so no force-push. Six files conflicted, each resolved by keeping both sides:

- `CallRuntime.kt`: main's voice engine (T-212) and this branch's call settings and audio input. The engine is the fifth parameter, where main's `CallService` passes it; the settings, input and dry run follow it.
- `CallService.kt`: main's engine and voice extras, the wake lock and the proof-audio extras from here, in one `start` and one `begin`.
- `VoiceFront.kt`: main's cancellation-safe pipeline build, with its TTS model, plus this branch's hands-free speech settings and voices. Named arguments from `CallRuntime`, because the two sides ordered the parameters differently. The hands-free model load could still leak if the call ended during it; fixed in the delta-check round.
- `SpeechModels.kt`: main's per-engine downloads, with Smart Turn passed in `ready`, `bytesToFetch` and `fetch`.
- `app/app/src/debug/AndroidManifest.xml`: main's `FOREGROUND_SERVICE_SPECIAL_USE` and this branch's `WAKE_LOCK`.
- `app/speech/NOTICE`: main's Supertonic entry, then this branch's paragraph.

The outbox from #18 and the key outside the repository from #15 merged without conflicts. The second merge (`cd1aed6`, T-221's push replies) conflicted only in `app/app/build.gradle.kts` and `app/gradle/libs.versions.toml`, where UnifiedPush's connector and ONNX Runtime now sit side by side; the debug manifest merged on its own. After the merge, on the Mac: `:call:test` green, and `:app:compileDebugKotlin` and `:app:compileDebugUnitTestKotlin` built, so the speech models accept Smart Turn together with main's TTS model.

**Command phrases** (Hydrogen 2 and 3, Sonnet 4):

- **A command from an earlier stretch stops acting once Burooj speaks again.** "send now" and "hold on" now behave alike when the spotter's hit lands less than 600 ms into a new stretch, which its lag makes common: neither ends nor holds the turn. A confirmed phrase at the end of the earlier stretch still comes off the words. Before, a late "send now" still ended the turn at the next pause, while a late "hold on" was dropped.
- **A phrase said on its own clears a waiting trailing phrase.** "hold on" said alone no longer takes a "hold on" off the end of the stretch before it.
- **The talk control clears a waiting trailing phrase.** Pressing Send now while a trailing phrase waits for the spotter sends at once, with every word.

**The phone side:**

- **An interruption, tested** (Sonnet 3). The decision moved into `CallRuntime.interruption`, so a plain JUnit test (`InterruptionTest`) checks it: hands-free always releases the talk control, push-to-talk only while talking. The checklist gains a mid-sentence phone call.
- **Spotter hits in the latency log** (Sonnet 2). The call logs speech starts, pauses and keyword hits with call-clock times. `summarise.py` prints each hit's lag after its stretch ended, and how far into the next stretch it landed.
- **The latency recipe** (Sonnet 1, 5, 6). It accepts `mWakefulness=Dozing` (always-on display) as well as `Asleep`, and stops on `Awake` or `Dreaming`. It prints "no audio files" only when the delete and the listing over adb succeeded. It builds the PR's head, not a fixed commit, and names the APK to put back.

Proofs, all on the Mac lane (`radio-mac-gradle`):

- **Red first:** four new timelines at `5809dbc` failed for their stated reasons (`rereview-red-call-test.log`, `rereview-red-call-test-messages.txt`): 41 tests, 4 failed. Two kept "send now" as a stray comma, one ended at 3550 ms instead of 2700, and one took "hold on" out of "tell Rose to hold on the line".
- **Green:** `rereview-green-call-test.log` (`cab2dfb`), 41 of 41. `rereview-final-tests.log`: every off-phone proof at `2201f02` with `--rerun-tasks` (`:call:test` 41 of 41, app unit tests 133 in 20 classes, none failed, `assembleDebug` built). `rereview-merge2-final-tests.log`: the same after the second merge, at `9c4ff73`: `:call:test` 41 of 41, app unit tests 205 in 29 classes (T-221's included), none failed, `assembleDebug` built.
- **Switch-offs:** `app/proof/call-switch-off-check.py` with 16 breaks (4 from T-211, 12 from T-213): all red, green before and after, at `2201f02` (`rereview-switch-off.log`) and at `9c4ff73` (`rereview-merge2-switch-off.log`). A first run at `9c4ff73` is kept as `rereview-merge2-switch-off-killed.log`: one break's Gradle run was killed from outside (exit -15) before any test ran, so it proved nothing, and the whole check was run again. `rereview-interruption-switch-off.log`: `InterruptionTest` red with the old rule, green restored.
- **Recipe stop paths:** `review-recipe-stop-paths.log`, regenerated against the fake `adb` in `app/proof/turn-latency/fake-adb/`. It has seven cases, adding a dozing screen through a full run and a dozing screen that wakes.
- **On the phone:** **not run: no ADB (phone off Wi-Fi)**. This covers run 6 with the spotter-hit table, Burooj's five turns, and the interruption.

## Review fixes (PR #12), at `9b47ba1`

From Hydrogen's review (finding 1 and 2) and Sonnet's (decision 8 and finding 3). Hydrogen's findings 3 to 5, k04's lost "ten", the 15 s slowdown and T-211's quoting bug are for T-241.

- **A spotter hit stays in its own turn** (Hydrogen 1). A hit that arrives after its turn ended, before Burooj speaks again or less than 600 ms into his next stretch, is dropped. Before, a late "send now" cut the next turn at its first pause and a late "hold on" held it for 30 s.
- **Command phrases never take Burooj's words** (Sonnet, decision 8; provisional). A phrase counts when the spotter hears it, or when it is said on its own after a pause. A transcript that only ends in one waits up to 1 s for the spotter and, unconfirmed, keeps every word: "tell Rose to hold on" goes to Otto as said, and the turn is not held. Without the keyword bundle, command phrases work only when said on their own.
- **An interruption stops a hands-free call's microphone** (Hydrogen 2). A phone call, another app's audio or a dead microphone is reported to the engine as the talk control's release, in every hands-free call, not only while it says listening. The engine shuts the gate and sends what was heard; the chip says **Mic off**; **Send now** starts listening again.
- **The latency recipe stops when the phone is used** (Sonnet 3): it needs the phone locked with its screen off, checks both every 10 s, and a trap ends the proof call, deletes the proof audio and restores the media volume it found, however the script stops.

Proofs:

- **Red first:** the seven new timelines failed for their stated reasons before the fix (`review-red-call-test.log`, `review-red-call-test-messages.txt`, at `48d2354`). One older timeline changed its expected time with the rule: "send now" at the end of a transcript now ends the turn when the spotter confirms it (3700 ms), not at the transcript (3550 ms).
- **Green:** `review-green-call-test.log` (the fix), and `review-final-tests.log`: every off-phone proof at `9b47ba1` with `--rerun-tasks`. `:call:test` 37 of 37 (23 hands-free, 14 push-to-talk), `:app:testDebugUnitTest` 74 tests in 11 classes, none failed, and `assembleDebug` built.
- **Switch-offs:** `app/proof/call-switch-off-check.py` now holds T-213's breaks beside T-211's, so they can be re-run from the repository: each criterion's rule, each path to a command phrase, and the three review fixes. `review-switch-off.log`: all 13 breaks turned their named timelines red, and the suite was green before and after (37 of 37).
- **Recipe stop paths:** `review-recipe-stop-paths.log`, against a fake `adb` that never reaches a device: unlocked or unreachable at the start, nothing changes; the screen waking or a hang-up mid-call, the call ends, the audio goes and the volume comes back.
- **The interruption on the phone** (that a real phone call stops the microphone and the chip says Mic off) is **not run: no ADB today**; it goes on Burooj's checklist.

## Recipes for the device proofs

Both need ADB, so the phone on Wi-Fi, and the phone lock on bjslab. The APK must be signed with bjslab's debug key (or the project keystore, once T-233 lands), so build it there.

**Phone run 6, latency** (an agent can run it; the phone locked with its screen off):

```sh
ssh bjslab 'export PATH=$HOME/.local/bin:$PATH RADIO_DEBUG_KEYSTORE=$HOME/.android/debug.keystore; D=/mnt/server-ssd/BJsWorkspace/scratch/cockpit-radio-T-213; cd $D/repo && git fetch -q origin pull/12/head && git checkout -q --detach FETCH_HEAD && git log -1 --format="testing %h %s" && cd app && cockpit resources run --profile local-small -- ./build.sh assembleDebug && flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock ./proof/turn-latency/turn-latency-proof.sh $D/repo/app/app/build/outputs/apk/debug/app-debug.apk $D/utterances $D/kws-bundle > $D/turn-latency-proof-7.log; python3 -I proof/turn-latency/summarise.py $D/turn-latency-proof-7.log $D/utterances/utterances.tsv'
```

It builds the PR's head at the time you run it; once the PR is merged, use `origin/main` instead of `pull/12/head`. It installs this build over main's. Afterwards, put main's build back under the phone lock with `adb install -r`. Either build main at `origin/main` in the same checkout, or use `/mnt/server-ssd/BJsWorkspace/scratch/cockpit-radio-device-proofs/main-4ea73ca.apk`, which is signed with the same key but is older than main. Never uninstall. The utterances and the keyword bundle stay in that scratch folder until then.

**Burooj's five turns** (`proof: human`):

1. With the phone on Wi-Fi, put this branch's build and the keyword-spotting files on it, from bjslab under the phone lock: build as above, then `adb install -r` the APK and `app/proof/push-private-files.sh $D/kws-bundle models_kws`. For one extra check, make the first call before pushing the bundle: the call should work, with `keyword spotter off` in the log.
2. Start a call with Otto from the app. It is hands-free: allow the microphone when asked. A first call may offer to download Smart Turn (11 MB).
3. Take five turns. Pause mid-thought in at least two, one of them after a number or an "and" ("remind me at … five"). End one with "send now" and, in another, say "hold on", pause, then finish the thought: check that Otto got every word you said after the pause. Say "tell Rose to hold on" in one, and check that Otto got all of it.
4. Once, while a call is listening, ring the phone or play something in another app: the chip should say Mic off, and Send now should start listening again.
5. Once, have someone ring the phone while you are mid-sentence. Then compare what Otto got with what you said: the words before the ring should arrive as the turn, and the sentence you were in may end where the ring cut it.
6. Say whether any turn was cut off mid-thought, and how the wait after you finish feels. Then put main's build back.

The call's log is `adb logcat -s RadioTurnTiming RadioVoiceFront RadioCall`.

## After the first rebase, at `0f14356` (history kept as `t-213-hands-free-rebase1`)

- **Call timelines:** `:call:test` passed: HandsFreeTurnsTimelineTest 15 of 15, PushToTalkTimelineTest 14 of 14 (`rebased-tests.log`).
- **App unit tests:** the first run, in the same job as `:call:test`, was killed for memory inside the job's 2 GiB limit during `:app:testDebugUnitTest`. Only 3 of the app's test classes had finished, all passing (`rebased-tests.log`, last lines). Run again on its own, with nothing left to compile, it passed: all 9 classes, 65 tests, none failed (`rebased-app-unit-tests.log`). Two tries on Daytona in between stopped before the app tests, because Maven Central answered 429 for a Robolectric jar.
- **Switch-offs:** all eight switches went red for the stated reason and green when restored (`rebased-switch-off.log`). They are the same switches listed below.
- **New after the rebase:** a timeline for a hands-free call's status. Main's status read "talking" whenever the gate was open, so a hands-free call never showed "asking" or "speaking". The timeline went red at `efdde0b` for that reason (`red-status-test.log`) and passes at `0f14356`.
- **`assembleDebug`** passed at `0f14356`.
- **Phone run 6** (the latency proof on the rebased APK): **not run: phone in use by Burooj** (`turn-latency-proof-6.log`). The app code that run 5 measured was ported onto main's rewritten call runtime and voice front, so run 5's numbers are for the code before the rebase. The recipe is in "Recipes for the device proofs" above.

Before the rebase: the timelines for criteria 1–3 went red first for the stated reason (`red-call-test.log` at `86d6a4a`; the late-command ones in `red-late-command-test.log` at `6a312fa`), and `final-call-test.log` has `:call:test` and `testDebugUnitTest` passing at `7bb3596`. `switch-off-final.log` switched off each behaviour in a throwaway worktree at `7bb3596`, ran only its timelines, and restored it:

- Criterion 1: verdicts always complete → the turn is cut at the pause, `[I need you to add]`. Restored: green.
- Criterion 2, "send now": spotter path off → the spotter-only timeline ends at 6000, not 3550. Transcript path off → the late-spotter timeline keeps "send now" in the text. Both off → the criterion timeline keeps "send now" in the text. The criterion timeline stays green with only one path off, because the other catches the phrase. Restored: green.
- Criterion 2, "hold on": spotter path off → the spotter-only timeline sends two turns. Transcript path off → the late-spotter timeline sends two turns. Both off → the criterion timeline sends two turns. Restored: green.
- Criterion 3: the slider line removed → the turn ends at 6600, not 5100. Restored: green.

Commits after `f9bc969` change only logs and documents.

## Criterion 4: the measurement

**This is synthetic speech, not Burooj's voice.** His voice was not available overnight and must not leave his devices. The 20 utterances are Kokoro voices (`am_adam`, `am_michael`, `am_eric`, `bm_george`, `bm_lewis`; `utterances.tsv`), played in place of the microphone through the real on-device pipeline: Silero VAD, Parakeet-EOU, Smart Turn v3.2, the keyword spotter and the call engine. A debug-only input started with an `am` intent did it, on the locked phone. The proof calls never sent a turn to a bot. "End of speech" is the last sample louder than 0.02 in each file; "end of turn" is when the call engine sent the turn.

Run 5, APK `64ee810` (the branch's final app code), 2026-12-13 13:01Z:

| # | Synthetic voice | Said | Heard as one turn | End of speech to end of turn (ms) |
|---|---|---|---|---:|
| u01.wav | am_michael | What's on my list for today? | what's on my list for today | 656 |
| u02.wav | bm_george | Add oat milk to the shopping list. | add oat milk to the shopping list | 566 |
| u03.wav | am_eric | How long until my next stop? | how long until my next stop | 1709 |
| u04.wav | bm_lewis | Remind me to call the depot at five. | remind me to call the depot at five | 1775 |
| u05.wav | am_adam | What's the weather looking like this afternoon? | what's the weather looking like this afternoon | 1731 |
| u06.wav | am_michael | Tell Rose I'll be home by seven. | tell rose i'll be home by seven | 2239 |
| u07.wav | bm_george | Did Klaw finish the build? | did claw finish the build | 1938 |
| u08.wav | am_eric | Read me my last message from Cook. | read me my last message from cook | 2003 |
| u09.wav | bm_lewis | Put gas in the car on my list for tomorrow. | put gas in the car on my list for tomorrow | 2156 |
| u10.wav | am_adam | What did Coach say about my run? | what did coach say about my run | 1905 |
| u11.wav | am_michael | How much did I spend on food this week? | how much did i spend on food this week | 2198 |
| u12.wav | bm_george | Schedule a dentist appointment for next Tuesday. | schedule a dentist appointment for next tuesday | 2062 |
| u13.wav | am_eric | Is there anything urgent in my email? | is there anything urgent in my email | 1708 |
| u14.wav | bm_lewis | Ask the librarian for a book about Kashmir. | ask the librarian for a book about kashmir | 2241 |
| u15.wav | am_adam | What time does the pharmacy close? | what time does the pharmacy close | 1937 |
| u16.wav | am_michael | Remind me to stretch when I get home. | remind me to stretch when i get home | 1693 |
| u17.wav | bm_george | Send Otto a note to plan the weekend. | send auto a note to plan the weekend | 2007 |
| u18.wav | am_eric | How many packages are left on the route? | how many packages are left on the route | 1642 |
| u19.wav | bm_lewis | Turn this into a task for tomorrow morning. | turn this into a task for tomorrow morning | 2289 |
| u20.wav | am_adam | Thanks, that's all for now. | thanks that's all for now | 1926 |

20 of 20 utterances measured: median 1932 ms, p90 2239 ms, min 566 ms, max 2289 ms.

### How it got here

The first measurement was slow, and two causes were found and fixed on this branch.

| Run | APK | What changed | Median | p90 |
|---|---|---|---:|---:|
| 2 | `2b30882` | first working run | 2812 ms | 3503 ms |
| 3 | `60ed215` | speech-to-text streams while Burooj speaks, so only the tail is left at the pause | 1960 ms | 2284 ms |
| 4 | `9662409` | the turn model runs after the stretch's transcript, not beside it | 1904 ms | 2133 ms |
| 5 | `64ee810` | command phrases also read from the transcript (no latency change expected) | 1932 ms | 2239 ms |

Run 1 (`turn-latency-proof-1.log`) stopped at the push step: a quoting bug in the scripts, fixed in `34dbac7`.

What the logs show about the remaining time (`segment in … ms after the pause (stt … ms)` and `turn model p=… in … ms`):

- The first two or three utterances of each call end about 0.5–0.75 s after the speech: 300 ms of silence to call the pause, about 120–220 ms of speech-to-text, about 80–100 ms of turn model.
- After about 15 s of the call, the same steps take 0.5–1.5 s of speech-to-text and 250–300 ms of turn model, with nothing else running beside them. The phone was locked with its screen off throughout; slower CPU clocks with the screen off are the likely cause, not checked. A call with the screen on, or Burooj's own use, may differ.
- Every turn model verdict on the latency set was complete (p 0.93–0.99), and no utterance was cut in two.

## The command phrases on the phone (synthetic, `turnproof_keywords`)

Run 5, APK `64ee810`:

| File | Said | Turn sent | End of speech to end of turn |
|---|---|---|---:|
| k01 | "Add oat milk to my list, send now." | add oat milk to my list | 1408 ms |
| k02 | "Remind me to call the depot, send now." | remind me to call the depot | 1531 ms |
| k03 | "Tell Rose the meeting moved, send now." | tell rose the meeting moved | 1638 ms |
| k04 | "Tell Rose the meeting moved, hold on." 4.0 s pause "to Thursday at ten." | tell rose the meeting moved to thursday at | 1675 ms |
| k05 | "Hold on." 3.5 s pause "What's the weather tomorrow?" | what's the weather tomorrow | 1482 ms |

The spotter reported every phrase (`keyword SendNow` three times, `keyword HoldOn` twice); "send now" ended each of its turns with its transcript, and "hold on" kept both held turns whole across the pause, with the phrases taken off.

Two things found on the way:

- **The spotter lags.** It reports a phrase about 650 ms after it is said. Once the turn model ran after the transcript, its verdict could end the turn first, and run 4 sent "add oat milk to my list send now". The engine now also reads a trailing "send now" or "hold on" from the transcript (`64ee810`), with timelines red first in `red-late-command-test.log`.
- **k04 loses its last word.** "Tell Rose the meeting moved, hold on … to Thursday at ten." came out as "… to thursday at" in runs 2–5: the recogniser drops "ten" at the very end of the file. Not investigated.

The spotter's thresholds (acoustic 0.25, boost 1.0) were not tuned: they fired on every synthetic command file. Burooj's voice may need them changed.

## Phone settings changed

None. Media volume was already 0, and each run set it to 0 again and checked it. Each run installed the debug APK over the last one and pushed the keyword-spotting files to `files/models_kws`. The synthetic audio was pushed to `files/turnproof_*` and deleted at the end of each run.

The end-of-run audio check also lists `files/bench/samples/supertonic-otto-M1.wav` and `supertonic-rose-F2.wav`. These are from T-212's voice bake-off, not this ticket, and were left alone.
