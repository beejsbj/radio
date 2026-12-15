# T-284: the prebuilt speech library no longer logs transcript text

soniqo's prebuilt `libspeech_android.so` (AAR 0.0.29) still logs `text='%.60s'`: the first 60 characters of every transcript and reply, at INFO, on the phone. T-282 fixed the source, which the app does not compile. This change rewrites those bytes in the packaged library at build time. It is a `shortcut:` until the native code is built from source (`app/speech/UPSTREAM.md`, "The prebuilt binary is modified").

| # | Criterion | Proof | Result |
|---|---|---|---|
| 1 | The built APK's `libspeech_android.so`, for every ABI it holds, has no `text='%.60s'` and has `text='%.0s' ` once | `:app:verifyDebugSpeechLogPatched` (runs after `packageDebug`, so `assembleDebug` runs it). Red: `criterion1-red.txt`. Green: `criterion1-green.txt`. Independent check, outside Gradle: `criterion1-independent.txt` | red then green |
| 2 | The build fails unless the original occurs exactly once; the length is kept | `NativeLogPatchTest` (8 tests: 0, 1 and 2 occurrences, already patched, same length, other bytes untouched, input not modified, the APK-side check). Red: `criterion2-red.txt` (against a stub). Green: `criterion2-green.txt` | red then green |
| 3 | The app still works with the patched library | CI's `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest :app:assembleDebug` on the PR head, and criterion 4 | see the PR |
| 4 | On the phone, a spoken turn leaves 0 lines with transcript text under the bridge's log tag | Device recipe below | **not run** (device runner, after 2 am) |

## Criterion 4: the device check (device runner, after 2 am)

Same recipe as T-282's (`docs/proof/T-282/README.md`, from PR #14), which this change finally makes pass on a phone. Synthetic TTS only, never Burooj's voice. Commit only counts.

1. Install the debug APK built at this PR's head (or later) on the phone, over ADB as `cockpit handbook s23+/capabilities` describes. Check first that it carries the patch: `unzip -p app-debug.apk lib/arm64-v8a/libspeech_android.so | grep -aoF "text='%.0s' " | wc -l` prints 1.
2. `adb logcat -c`, play one synthetic TTS utterance (generated on bjslab) into a call, and let one full turn end, as T-282's step 3 says (a `proof_audio` call; with Burooj enrolled, `--ez proof_skip_own_voice true`).
3. Dump Radio's whole log by its process id, while the call still runs, to a file on bjslab outside the repo: `pid=$(adb shell pidof -s dev.burooj.cockpitradio)`, then `adb logcat -d --pid="$pid" > <scratch>/radio.log` (revised by T-347: by process as well as tag). Never commit it.
4. Count, and commit only the counts, with the head SHA, in `device-logcat-count.txt`:
   - `grep -c "RadioTurnTiming.*turn-end atMs=[0-9]* chars=[1-9]" radio.log`: at least 1, or the run proves nothing (the positive control, from the call's own speech events);
   - `grep -c "Speech.*event type=" radio.log`: the bridge's event lines, at least 1;
   - `grep -c "text='[^']" radio.log`: **0** (the criterion, across all of Radio's lines; with the patch every event line reads `text=''`);
   - `grep -c "text='%" radio.log`: 0.

Expected: the first count is at least 1 and the others are 0. If `text='` followed by a character is ever non-zero, the APK on the phone is not this build.
