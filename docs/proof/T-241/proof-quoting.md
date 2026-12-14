# T-241, item 2: the no-audio check in `app/proof/call-locked-proof.sh`

`adb shell run-as "$package" sh -c '…|…||…'` passes several arguments. adb joins them with spaces and the phone's shell parses the line again, without the quotes: it split at `|` and `||` itself, so `run-as` ran only `sh -c find`. When `run-as` failed (a build that isn't debuggable), or the listing was empty for any reason, the `|| echo "no audio files"` printed its pass line anyway.

The fix sends each command as one argument that keeps its quotes (as `bakeoff-locked-proof.sh` and `push-private-files.sh` already do), and the check fails when it can't list the files. It lives in `app/proof/private-files.sh`.

**Proof:** `app/proof/test-private-files.sh`, which stands in for `adb shell` the way the real one behaves (join, then a shell parses the line). Round 2 of the review added: an empty listing fails (the proof saw nothing); a missing `files/` folder fails but a missing `cache/` folder (a fresh install) does not; any line that isn't a path under `files/` or `cache/` fails, so a `run-as:` error still fails when its exit status is lost on the way back (`FAKE_ADB_LOSE_STATUS=1`); every audio extension in `AUDIO_EXTENSIONS`, in any case.

- Against the old commands (`LIB=app/proof/fixtures/old-private-files.sh`, kept in the repo): **30 of 35 checks fail**. A `.wav` in the cache still prints "no audio files", and a refused package prints it too. The 5 that pass are the clean-files cases and the ones that expect a pass.
- Against the fix: **35 of 35 pass**.

Not run: the script on the phone (`not run: no ADB (phone off Wi-Fi)`). Recipe: `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/call-locked-proof.sh APK 10` on bjslab; its last section should say `no audio files (N files listed)` with N above 0, and the script exits 0.
