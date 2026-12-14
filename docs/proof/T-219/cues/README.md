# Cue files for Burooj to listen to

**Not produced yet.** The cues are rendered by Radio on the phone (on-phone Kokoro), so only the phone can make
the files that show how they sound in Hermes's voice. The rendering ran on 2026-12-13 at 13:04Z in the engine's default voice, but
the proof script's step that copies the files out ran after a voice-change test (to `ff_siwis`) that
could not be undone: `am` can't pass an empty argument. The default-voice files were then replaced, so the only
files copied out are the `ff_siwis` ones, in `../device-run-1/cues-ff_siwis-voice-change-test/`. They show the
re-render on a voice change. They are not Hermes's voice, so they are not what to judge.

The phone then went to Burooj for the day, so the rerun is `not run: phone in use by Burooj`.

## To get the default-voice files (one command, on bjslab, with the debug APK of this branch)

The debug build must be the one installed, because the files are read with `run-as`. With the phone locked:

```sh
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/proof/cue-latency-proof.sh app-debug.apk /tmp/t219-out 10
```

It leaves the cue files in `/tmp/t219-out/cues/` (copy them over this folder), the timing log in
`/tmp/t219-out/cue-latency-logcat.txt`, and `python3 app/proof/cue-latency-table.py` makes the table from it.
Or, with the debug build installed and a call open on the phone, only this reads the files out:

```sh
adb shell run-as dev.burooj.cockpitradio ls files/cues
adb exec-out run-as dev.burooj.cockpitradio cat files/cues/heard-you.<hash>.wav > heard-you.wav
```

The phrases, so you know what to listen for: "Heard you." · "Working on it." · "Done." · "Switching to <bot>." ·
"Needs a yes or no." · "Switching to direct mode." · "No signal." They are generated speech, not anyone's voice.
