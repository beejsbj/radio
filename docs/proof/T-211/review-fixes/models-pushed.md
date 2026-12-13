# Speech models pushed to Burooj's phone (T-211 review fixes)

So Burooj's first call downloads nothing, the speech model set was put in Radio's private files on
the S23+ over ADB on 2026-12-13 at 11:25 UTC, from bjslab, under the phone lock, with the phone
locked and dozing throughout (see `push-models.log`).

- **What:** the 29 files of soniqo's default set without the enhancer (Silero VAD v5, Parakeet-EOU
  120M INT8, Kokoro 82M at `b561586…` with its dictionaries and eight voices), 330,228,268 bytes,
  fetched from Hugging Face by `app/proof/fetch-models.sh`, plus the markers `ensureModels` writes
  (`version.txt` 6, `model-set.txt`, `precision.txt`, `kokoro-revision.txt`), so both the old and
  the fixed `ModelManager` treat the set as complete.
- **Where:** `/data/user/0/dev.burooj.cockpitradio/files/models` (the debug app's private files).
- **How:** `app/proof/push-models.sh` stages them in `/data/local/tmp/radio-models`, force-stops
  Radio (no call was running), copies them in with `run-as`, swaps the directory, checks every
  file's size against bjslab's copy (all 29 matched), and deletes the staging copy.
- **Found before:** the phone already held a complete set: the first proof run's download had
  finished on its own after that call ended (markers written 06:10 local). The push replaced it
  with an identical set.
- **Not changed:** no APK was installed by the push, and no phone setting was changed.
- **Permissions:** the copy left the model files mode 0666 inside the app's 0700 data directory.
  At 11:43 UTC, after `call-locked-proof-3.log`'s call, they were set to 0700 directories and
  0600 files (end of that log); `push-models.sh` now does this itself. Radio's `files` directory
  was already 0777 before the push (another worker's `bench` dir, 06:03 local); left as found.
- **Later APK:** `call-locked-proof-3.log` installed the debug APK built at `109c504` (sha256
  `22d1dde0…6e433`), the same app code as the pushed branch. Its 45-second locked call left
  `files/models` at 333,783 KB: nothing was downloaded or wiped.

To remove them: `adb shell run-as dev.burooj.cockpitradio rm -rf files/models` (the next call then
asks before downloading on mobile data, or downloads on Wi-Fi), or uninstall Radio.
