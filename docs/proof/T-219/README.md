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

## 5. Merge of origin/main (2bc0404) and hands-free cues

Merged `origin/main` into `t-219-cues` (no rebase, no force-push). Conflicts in eight files, resolved keeping both sides:
`CallEvent.kt` (T-213's hands-free settings, plus the `cues` switch and `roster`), `CallEngine.kt`, `CallRuntime.kt` (T-213's hands-free
gate and settings, plus cue preparation; my `RadioSettings` handle renamed `radio` because main's runtime already has a `settings`),
`CallService.kt`, `VoiceFront.kt`, `BotListScreen.kt` ("Feel" beside "Notifications"), `MainActivity.kt` (the updater and the setup screen, plus the Feel page), `docs/dev.md`.
`cue_voice_reset_1` still runs once (`RadioSettingsTest`).

New from the interaction check (hands-free: the gate and microphone stay open while a cue sounds):

- A cue could be heard by the recogniser as Burooj, become a turn, and cause another "heard you", and so on. Fix: the cue player reports when a cue
  sounds (`CallEvent.CueSounding`), and the engine ignores speech that starts then and command phrases heard then, as it does for a reply.
  Red first: [red-hands-free-cues-call.log](red-hands-free-cues-call.log) (the turn "heard you" is sent; the keyword in the cue ends the turn); goes red when the keyword rule is removed:
  [mutation-keyword-ignored-while-cue-sounds.log](mutation-keyword-ignored-while-cue-sounds.log).
- A cue could play during an interruption. Fix: `CuePlayer.hold()` on an interruption, `release()` when the gate opens; red first: [red-hands-free-cues-app.log](red-hands-free-cues-app.log).
- Green: [green-after-merge-2bc0404.log](green-after-merge-2bc0404.log): call 64 of 64, app 334 of 334, `assembleDebug` OK.
- Two T-213 tests (`a late hold on…`, `a late send now…`) have Burooj speak 50 ms after his turn went, which is now inside "heard you"; they run with cues off, because they test the spotter's lateness.
- Not run: `no ADB (phone off Wi-Fi)`, the proof that the S23+ microphone hears a cue at all (echo canceller).
