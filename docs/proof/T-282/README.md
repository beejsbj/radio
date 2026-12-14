# T-282: no transcript text in the native log

Criteria and their proofs are in the PR body. This folder holds:

- `red.txt`: the targeted test `audio.soniqo.speech.NativeLogTest` on the unchanged bridge (`origin/main` e8b015cd). Both tests fail: the event log line formats `text='%.60s'`, and it has no `text_len`.
- `green.txt`: the same test after the change, passing.
- `device-logcat-count.txt` (criterion 3): written by the device runner, not yet run.

## Criterion 3: the device check (device runner, after 2 am)

Run on bjslab, with the phone reached over ADB as `cockpit handbook s23+/capabilities` describes. Do not run this on Burooj's own voice. Use synthetic TTS only.

1. Install the debug APK built at the PR head on the phone. Confirm the models are present (the first call downloads them).
2. Clear logcat: `adb -s <phone ADB name from local settings> logcat -c`.
3. Play one synthetic TTS utterance (generated on bjslab, for example with the Kokoro voice) into the phone's microphone path, and let one full turn finish (a reply comes back).
4. Dump the bridge's log: `adb -s <phone ADB name> logcat -d -s Speech:I > <a bjslab-local scratch path outside the repo>/speech.log`. Keep this file on bjslab. Never commit it.
5. Count, and commit only the counts:
   - `grep -c "event type=" speech.log` (positive control: must be at least 1, or the run proves nothing);
   - `grep -c "text='" speech.log` (the criterion: must be 0);
   - `grep -c "text_len=" speech.log` (must equal the first count once the native build is from source).

**Expected result on this PR alone: `text='` count is not 0.** The phone runs `libspeech_android.so` from soniqo's prebuilt AAR (`audio.soniqo:speech:0.0.29`, see `app/speech/UPSTREAM.md`). That binary contains the same `text='%.60s'` format string. The source change in `app/speech/src/main/cpp/jni_bridge.cpp` reaches the phone only when the native libraries are built from source (the `externalNativeBuild` path, which UPSTREAM.md describes and which needs Daytona). Until then the device count stays non-zero, and criterion 3 stays open.

Record the counts in `device-logcat-count.txt` (counts and the head SHA only, no log lines).
