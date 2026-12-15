# T-282: no transcript text in the native log

Criteria and their proofs are in the PR body. This folder holds:

- `red.txt`: the targeted test `audio.soniqo.speech.NativeLogTest` on the unchanged bridge (`origin/main` e8b015cd). Both tests fail: the event log line formats `text='%.60s'`, and it has no `text_len`.
- `green.txt`: the same test after the change, passing.
- `device-logcat-count.txt` (criterion 3): written by the device runner, not yet run.

## Criterion 3: the device check (device runner, after 2 am)

Run on bjslab, with the phone reached over ADB as `cockpit handbook s23+/capabilities` describes. Do not run this on Burooj's own voice. Use synthetic TTS only.

1. Install the debug APK built at the PR head on the phone. Confirm the models are present (the first call downloads them).
2. Clear logcat: `adb -s <phone ADB name from local settings> logcat -c`.
3. Play one synthetic TTS utterance (generated on bjslab, for example with the Kokoro voice) into a call, and let one full turn end. The simplest route is a `proof_audio` call (`docs/dev.md`, the latency proof). With Burooj enrolled, add `--ez proof_skip_own_voice true`, or the own-voice gate hears the synthetic voice as someone else's and no turn ends (T-347).
4. Dump Radio's whole log, by its process id as well as by tag (revised by T-347): a line under another tag is still Radio's, and another process's `Speech` line is not. While the call is still running, `pid=$(adb -s <phone ADB name> shell pidof -s dev.burooj.cockpitradio)`, then `adb -s <phone ADB name> logcat -d --pid="$pid" > <a bjslab-local scratch path outside the repo>/radio.log`. Keep this file on bjslab. Never commit it. If Radio restarted during the run, the dump has only its last process: run again.
5. Count, and commit only the counts:
   - `grep -c "RadioTurnTiming.*turn-end atMs=[0-9]* chars=[1-9]" radio.log` (the positive control, from the call's own speech events: a turn with words ended. It must be at least 1, or the run proves nothing);
   - `grep -c "Speech.*event type=" radio.log` (the bridge's event lines);
   - `grep -c "text='" radio.log` (the criterion, across every one of Radio's lines: must be 0);
   - `grep -c "text_len=" radio.log` (must equal the bridge's event count once the native build is from source).

**Expected result on this PR alone: `text='` count is not 0.** The phone runs `libspeech_android.so` from soniqo's prebuilt AAR (`audio.soniqo:speech:0.0.29`, see `app/speech/UPSTREAM.md`). That binary contains the same `text='%.60s'` format string. The source change in `app/speech/src/main/cpp/jni_bridge.cpp` reaches the phone only when the native libraries are built from source (the `externalNativeBuild` path, which UPSTREAM.md describes and which needs Daytona). Until then the device count stays non-zero, and criterion 3 stays open.

Record the counts in `device-logcat-count.txt` (counts and the head SHA only, no log lines).
