# T-219 proof: cues in Hermes's voice

## 1. Every event has its cue (timeline test): passed

`CuesTimelineTest` (app/call): one scenario per cue, a coverage test that compares the cues that played with `Cue.entries`,
and the rules around them (once per turn, not for another bot's approval, off when the switch is off).

- Red first, for the stated reason: [red-cues-timeline-test.log](red-cues-timeline-test.log): 10 of 27 fail at 8cd462a, every one
  "no cue was played"; the 17 that already pass are the negative cases (nothing plays when it shouldn't).
- Green on the final code (rebased on main at bdd2192; code at b03499b): [final-call-test.log](final-call-test.log) (27 of 27), [final-app-tests.log](final-app-tests.log) (77 of 77), [final-assemble.log](final-assemble.log) (debug APK builds); counts in [test-counts.txt](test-counts.txt).
- Goes red when a cue is removed: [mutation-done-rule-removed.log](mutation-done-rule-removed.log): with only the Done rule
  removed from `CallEngine`, `working plays once when Otto starts a tool, and done follows…` and `every cue has a
  scenario that plays it` fail (2 of 27).
- App side: [final-app-tests.log](final-app-tests.log): `CueCacheTest` (rendered once, re-rendered on a voice change, a new bot renders only
  its own cue, a failed render leaves no file), `DebugCueEventsTest`, `RadioSettingsTest`, and the T-211 tests still pass.

## 2. Cues start fast (S23+): inconclusive on the final commit; measured on 2297d1c, `not run` since

Burooj took the phone back on 2026-12-13 at about 14:03Z, so the run on the final commit is
`not run: phone in use by Burooj`. The run below is the one made before that, with the phone locked and media volume 0, from the
app's own timestamps, on the debug build of commit 2297d1c (the later commits only add debug settings and log fields; the
engine, the player and the cache are unchanged).

- 10 runs of each of 6 events: [device-run-1/cue-latency-table.md](device-run-1/cue-latency-table.md); raw log
  [device-run-1/cue-latency-logcat.txt](device-run-1/cue-latency-logcat.txt); script output
  [device-run-1/proof-script-output.log](device-run-1/proof-script-output.log).
- **Event to the first cue frame written to the audio track: median 38.5 ms, worst 58.1 ms** (60 runs). Per cue: done 38.3 / 42.0,
  heard-you 38.9 / 53.2, needs-yes-or-no 40.5 / 48.9, no-signal 39.5 / 58.1, switched-to-direct 36.0 / 49.9, working 37.8 / 50.6
  (median / worst, ms).
- **Not measured: "switching to <bot>".** The debug app had no bot list, so Rose's clip wasn't rendered and the cue was
  skipped (as designed). The later commit adds `--es bots otto:Otto,rose:Rose` to the debug settings, which the script now uses.
- Also logged: first frame *presented* by the audio system (`AudioTrack.getTimestamp`): median 64.5 ms, worst 165.9 ms. 49 of the 60
  were 55 to 82 ms; 11 (all 10 runs of "needs a yes or no", and one "heard you") were about 150 to 166 ms, roughly 100 ms later
  than the rest, although the app wrote their first frame as early as the others. My reading, not confirmed: those cues came after the audio
  output had been idle for several seconds (the script fires events 2.6 s apart, and "needs a yes or no" follows a skipped cue),
  and the output waking from standby is what costs the 100 ms. The run's log didn't record the idle gap; the later commit does
  (`since_last_cue_ms`, `perf_mode`), and `cue-latency-table.py` splits the presented times by it. In a real call cues come
  after long silences, so this is the number to watch. Not mitigated; see the shortcut in the PR.

**Target and why.** Start within 100 ms of the event, median 50 ms or better: a response inside 100 ms feels
simultaneous with the thing that caused it, and the ticket asks for "well under 100 ms". To get there nothing is
synthesized, decoded or resampled when a cue is due: the clips sit in memory at the device's own output rate (48 kHz), the track is a
low-latency one, and a worker already waits for the request. The 38 ms is mostly building the track (13–16 ms) and starting it (12–16 ms).

## 2b. The cues switch and the re-render (S23+, same run): passed

- Off: all 7 events fired, the engine returned no cue for any of them, nothing played
  ([device-run-1/cues-off-logcat.txt](device-run-1/cues-off-logcat.txt): `cues=[]` ×7, 0 `cue_played`); back on, the next event played
  (1 `cue_played`).
- A voice change re-renders: `rendered 7 cues (voice='default') in 17455 ms`, then after `cue_voice=ff_siwis`
  `rendered 7 cues (voice='ff_siwis') in 52727 ms`, and the old files were removed
  ([device-run-1/cues-after-voice-change.txt](device-run-1/cues-after-voice-change.txt) lists both sets while the new ones were rendering;
  the final listing in the script output has only the new ones).
- The `am` intent to put the voice back failed (`am` can't pass an empty string), so the phone's debug app was left on `ff_siwis`. Fixed in
  the script (`--es cue_voice default`) and not rerun.

## 3. Nothing was spent: passed

No paid API was called. The cues are rendered by Kokoro on the phone, from the speech models already in the app's files (no download). No
ElevenLabs, OpenAI or other service is used, and no dependency was added. Plugin, backend and Hermes Agent are untouched.

## Not run

- The phone proofs on the final commit, `not run: phone in use by Burooj`. Recipe, one command on bjslab with the phone locked and
  the debug APK of this branch: `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/cue-latency-proof.sh app-debug.apk /tmp/t219-out 10`, then `python3 app/proof/cue-latency-table.py /tmp/t219-out/cue-latency-logcat.txt`.
  It also leaves the default-voice cue files in `/tmp/t219-out/cues/`: see [cues/README.md](cues/README.md).
- `proof: human`: whether the cues sound right.

## 4. Review fixes (Hydrogen's five findings on PR #13)

Each was written test-first: [red-review-fixes-tests.log](red-review-fixes-tests.log) (29 call tests with 2 red, 88 app tests with 8 red,
every one for the stated reason; the tests compiled against seams that changed no behaviour), then the fixes, then
[green-review-fixes.log](green-review-fixes.log) (call 29 of 29, app 88 of 88, `assembleDebug` OK; `:call:test` was already
up to date from the first green run). One old assertion in `CueCacheTest` ("the old voice has nothing left to play") was
replaced, because it contradicts finding 1 on purpose: a cue now plays from its newest file until the new voice has rendered it.
Device proofs on this commit stay `not run: no ADB (phone off Wi-Fi)`; recipe in section 2.

## 5. Merges of origin/main and hands-free cues (reviews of a0b8a54)

Merged `origin/main` twice, by merge (no rebase, no force-push): 2bc0404 (T-213 and the rest) and 889f0b9 (T-231, the output primer).
The first had conflicts in eight files, resolved keeping both sides (`CallEvent`, `CallEngine`, `CallRuntime`, `CallService`, `VoiceFront`,
`BotListScreen`, `MainActivity`, `docs/dev.md`); the second in `VoiceFront` only, keeping the primer's start, stop and stop-path wiring and
the cues' wait before a reply's first audio, `hold` on an interruption, `release`, and `close`. `cue_voice_reset_1` still runs once (`RadioSettingsTest`).
Green after each merge: [green-after-merge-2bc0404.log](green-after-merge-2bc0404.log), [green-after-merge-889f0b9.log](green-after-merge-889f0b9.log).

### What a cue does to an open microphone, and what review changed

First version (a0b8a54): a speech stretch that started while a cue sounded was ignored whole. Opus showed this loses Burooj's real words: T-213's two
late-keyword tests, put back to cues on, failed ("remind me to call the depot" became "to call the depot"), and so did a 4-second follow-up. I had moved those two
tests to cues off, which hid it. Now:

- The player reports which cue sounds and when; the engine knows its words (`Cue.phrase`). A stretch that **began after the cue did** has the cue's own words
  taken out (`CueEcho`): all of it if that's all it is (including near misses like "hurt you", so a mishearing can't become a turn and start a loop), or the cue's words
  at its start or end. Everything else he says is his, however long it runs. T-213's two tests are back to cues on, unchanged from main.
- A command phrase heard while a cue sounds is ignored unless it was said in speech that began before the cue (Hydrogen H2: the spotter lags).
- Red first, with failure messages: [red-echo-matching-call.log](red-echo-matching-call.log) (13 red), [red-echo-matching-app.log](red-echo-matching-app.log) (4 red).
  Mutation (cue window left out of keyword handling): [mutation-cue-window-keywords-removed.log](mutation-cue-window-keywords-removed.log).
- Other findings fixed in the same round: Opus 4 and Hydrogen H1 (a cue the worker had taken could play over an interruption: the request now carries the generation it
  was asked under, and `held` is checked as it starts); Opus 6 (the cues switch is read from its current value, so a flip before the runtime starts listening is told); Opus 3
  (cues return when a phone call ends or the gate opens; see docs/dev.md for why not on "focus regained"); Hydrogen H4 (a damaged cue file no longer counts as rendered).
- Not in this PR (T-249): cue words leaking into a push-to-talk turn. Cues are still `not run` on the phone: `no ADB (phone off Wi-Fi)`.

### Round 3 (Opus and Hydrogen on efd7d1f)

- **An echo that strips to nothing leaves no trace** (Opus 1): it had cleared a waiting "hold on", moved the pause, and let the turn model's "complete" end a paused turn.
  `HandsFreeTurns` now restores all three. Opus's two cases are tests. Red: [red-round-3-call.log](red-round-3-call.log) (6 red: `[remind me to call, the depot at five]`, `[tell Rose the meeting moved, to Thursday at ten]`, a chain of three "heard you"), then [red-round-3b-call.log](red-round-3b-call.log) (4 red).
- **No chain** (Opus 2): a turn made only of speech heard while a cue sounded plays no "heard you". Test: a leak of "you" with every cue gives one cue, and the stray word goes to the bot once.
- **Late stamp** (Opus 4): the engine takes the earlier of when it asked and when the report is stamped; the runtime also stamps the report before queueing it. Test with the report 700 ms late.
- **Edges and short sentences** (Opus 3, Hydrogen H1): whole-stretch matching needs the same number of words, each the cue's word or a near mishearing with the same first letter; edges take exact words only; a one-word cue takes only itself. "how are you", "are you", "done 1", "are you also…" stay; "heard you wait" keeps "wait"; "hurt you" is still dropped. Known limits are in docs/dev.md (tune on phone logs, T-249).
- **Stop by cue** (Hydrogen H2): a stop report closes the cue it names. Test with an older cue whose stop report is lost.
- **Opus 5 (honest note):** the pair "speech that began before the cue…" / "the same words that began after…" was green when written (it guards a rule the first version already had); it is not red-first evidence. The tests above are.
- Green: [green-round-3.log](green-round-3.log): call 92 of 92, app 358 of 358, `assembleDebug` in its own run. `origin/main` had not moved. Device proofs: `not run: no ADB (phone off Wi-Fi)`.

### Round 4 (Haiku on 6d67de7)

- **An echo changes no state at all** (Haiku 1). The snapshot-and-restore of round 3 could overwrite his real transcript's pause when the echo started before it
  arrived (his turn was then never sent). Removed. A stretch's start now changes nothing; the hold is cleared and the pause set only by a stretch that carries his words;
  the turn model's complete verdicts are a set of pauses, so a verdict on an echo's pause can't overwrite his. Red first: [red-round-4-call.log](red-round-4-call.log)
  (`expected [remind me to call the depot] but was []`); the round-3 cases stay green.
- **Skipped cues** (Haiku 2): only the newest ask of a phrase is kept, so a cue the player skipped doesn't start the next one's window early. Red: `…moved[, send now]` (the command was ignored).
- Known limits (T-249): Haiku 3, 4 and 5, in docs/dev.md and the PR body.
- Green: [green-round-4.log](green-round-4.log): call 94 of 94, app 358 of 358, `assembleDebug` in its own run. `origin/main` moved (a smoke test and `app/proof/fake-backend.py`), touching none of these files: no merge this round.

### Round 4, Opus on 6d67de7 (R1 to R7)

- R1, R2 (the echo's restore undoing his real stretch): fixed by the round-4 change above, "an echo changes no state". Both are tests now; they pass on the fix
  (Opus reproduced them red at 6d67de7; I did not re-run them there).
- R3 (a leak chains through the bot's "working" cue, ten stray turns): a quiet turn plays no "working" and so no "done" (`SentTurn.quiet`). Red first:
  [red-round-4b-call.log](red-round-4b-call.log) (`[add milk to the list, you, you, you, you you, …]`). After: his one real turn has its own cues, each leaking once: two stray words, then it stops while the backend answers; with a refused or silent backend it kept chaining through "No signal." until round 5 (below).
  The test pins that, not Opus's "exactly one stray", because his turn's own "heard you" and "working" both leak.
- R7 (his real follow-up got no "heard you"): a stretch counts as a possible echo only if it began in a cue's window **and** has at most 4 words (the longest cue). Red: `both turns were acknowledged expected [HeardYou, HeardYou] but was [HeardYou]`.
  R4 ("yes" during "Needs a yes or no."): kept and sent; it is short, so it still gets no "heard you" (known limit, T-249).
- R6 (a skipped cue's stale ask): the newest ask of a phrase only, and only an ask within 4 s before the report. R6 and its control pass.
- Docs: the duplicated interruption paragraph in docs/dev.md is removed, and the "partial echo reaches the bot once" line now says it plays no cue.
- Green: [green-round-4b.log](green-round-4b.log): call 101 of 101, app 358 of 358, `assembleDebug` in its own run.

### Round 5 (Haiku and Opus on 43c2231; the last authorised round)

Red first: [red-round-5-call.log](red-round-5-call.log), 5 failures on 43c2231's code before the fix (the logged messages are the tests' own).

- **Blocker A (Haiku S3 and S3b, Opus S5).** A quiet turn that was refused or timed out played "No signal.", and its leak was the next quiet turn: 45 cues in 60 s with a refused backend (S3), 26 cues and 28 turns in 5 min with a silent one (S3b), 14 turns with a failing one (S5). A quiet turn now plays no cue at all, "No signal." included (`noAnswer`). Opus's S5b (refused, backend unreachable) takes the same path as S3, so it has no test of its own.
- **Blocker B (Haiku S4).** A stretch the recogniser wrote nothing for, that began inside a cue's window, is an echo: it no longer clears a waiting "hold on" or moves the pause (`CallEngine.segment`).
- **Ask-age rule removed (Haiku S8c).** A report stamped 4.5 s late dropped its ask, and slow recognition then let "heard you" echoes start five more turns. No test needed the rule; R6 and T4 stay green.
- **R6 test.** The spotter's hit moves from 60.5 s to 61.2 s, after the cue's stop report at 60.94 s, so only the stale window of the skipped cue could make it an echo's. Red at 6d67de7's code, green now: see below.
- **Opus S2d, S2e, S2f (an echo between his transcript and the spotter's hit).** Tried with `holdDuringEcho`: S2d and S2f pass on 43c2231 already (I could not reproduce them from the description); S2e (hit a second late) fails both before and after this round. No fix here, no test added: left for T-249.
- Docs: `docs/dev.md` now says what an echo can still do. Comment on `MAX_ECHO_WORDS` corrected.

### Default off, and the port to the new history (after round 5)

The orchestrator's decision (the review budget is spent, and every open finding is a loop or a drop that happens only while cues play): cues land **opt-in**. `RadioSettings.KEY_CUES` now defaults to `false`; the Feel page's "Spoken cues" switch says they are experimental and may talk over him on speaker; turning it on works as before. T-249 carries the known limits and the five-word leak loop.

- Red first: [red-round-6-default-off.log](red-round-6-default-off.log): `CuesSwitchTest > a fresh install has cues off and no cue plays in a call` (`expected:<false> but was:<true>`) and `RadioSettingsTest > cues are off ...`. Green after the flip: [green-default-off.log](green-default-off.log).
- The branch was ported onto the rewritten history (beejsbj/radio) and `origin/main` merged (no rebase): see the merge commit message.
- Phone proofs are `not run` (the device runner does them). The proof script turns the switch on itself, so a cue-latency run is unaffected by the default.

### Opus on 1c2e20f3 (two blockers and a text fix)

- **B1, the "hold on" reset.** `HandsFreeTurns` clears the hold when a stretch is known to be his speech (`segment`), not when it starts (`speechStarted`, main's). With no cue sounding that is the one difference from main; it makes a late hold end at the normal pause. Accepted openly as a T-213 change. Red at main's code, green here: [red-round-7-hold-on.log](red-round-7-hold-on.log) (`expected:<8861> but was:<35861>`). Named in `docs/dev.md`'s hands-free section.
- **B2, a stored `cues_enabled=true`.** `RadioSettings` removes the stored value once (`cues_default_off_1`, like the voice reset); a switch-on after that is kept. Red first: [red-round-7-cues-reset.log](red-round-7-cues-reset.log). `cue-latency-proof.sh` now reads the value after the app's reset and puts it back at the end (checked with `bash -n` only: **not run**, no phone).
- **Switch text.** "Short spoken cues during calls (experimental; may talk over you on speaker)." "Working", "done" and "needs a yes or no" cannot play in a real call yet; not wired here.

