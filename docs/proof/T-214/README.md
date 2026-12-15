# T-214 proofs: the Feel page, feedback and timings

Branch `t-214-feel-page`. Every proof below was run on the branch's final commit unless it says otherwise. The phone (S23+) was off Wi-Fi on 2026-12-13, so no device proof ran; each has its recipe below.

| # | Criterion | Proof | Result | Evidence |
|---|---|---|---|---|
| 1 | The after-call tap reaches bjslab | Plugin contract test: the tap is stored with the call's settings, mode 600 | **passed** | `plugin-tests-bjslab.log` (`test_the_after_call_tap_is_stored_with_the_calls_settings`, `test_records_are_private_files_in_private_folders`); app side `FeedbackCodecTest`, `CallFeedbackTest`, `FeelScreenTest` in `app-tests-final.log` |
| 1 | | Device: tap "Felt off" after a call, the record is on bjslab with the call's settings | **not run: no ADB (phone off Wi-Fi)** | recipe A |
| 2 | The spoken marker works | Timeline test: "Radio, that felt off" marks the moment with the settings and the last 30 s of transcript, and never reaches the bot | **passed** (red first: `red/engine-marker-off.txt`) | `FeelTimelineTest`, `app-tests-final.log`; plugin `test_the_spoken_marker_is_stored_with_its_settings_and_transcript_and_never_logged` |
| 2 | | Device: a call produces the marker's record on bjslab | **not run: no ADB (phone off Wi-Fi)** | recipe B |
| 3 | Timings are recorded | Timeline tests: end-of-turn latency and time to first audio per turn, kept across a switch to another bot | **passed** (red first: `red/engine-first-audio-dropped.txt`) | `FeelTimelineTest`, `CallFeedbackTest`; plugin `test_a_calls_timings_are_stored` |
| 3 | | Device: after a call, its timings are on bjslab | **not run: no ADB (phone off Wi-Fi)** | recipe C |
| 4 | No audio is stored | Plugin tests: the intake refuses audio bodies, multipart, audio fields, `data:` URIs and long unbroken strings with 415 `audio_refused`, storing nothing | **passed** (red first: `red/plugin-audio-guard-removed.txt`) | `plugin-tests-bjslab.log` |
| 4 | | `find` for audio files in the intake's test store | **passed** | `test_a_find_for_audio_in_the_intakes_store_finds_none` runs `plugin/proof/feedback-no-audio.sh` over the store after every kind of record and two refused uploads: 3 JSON records, no audio. `test_the_find_notices_an_audio_file` shows the script reports a WAV |
| 4 | | The same `find` on bjslab's live store | **not run: the intake is not deployed until this PR merges** | `plugin/proof/feedback-no-audio.sh ~/.hermes/plugin-data/cockpit/feedback` after recipe C |
| 5 | The grouping procedure is written down | `docs/feedback-grouping.md`, with `plugin/feedback-report.py` (tested: `test_the_grouping_report_groups_by_arrangement_and_keeps_words_out_unless_asked`) | **passed** | the commit that adds it, `3a6dd3c` |

Also run on the final commit: `assembleDebug` (`assemble-final.log`; signer `8063da54…98ca`), the whole plugin suite on the Mac (`plugin-tests-mac.log`, Hermes-free set) and on bjslab with Hermes Agent (`plugin-tests-bjslab.log`, 334 passed), and every app and engine unit test (`app-tests-final.log`, 534, 0 failed). The privacy check that Burooj's words never reach a log is in the marker's plugin test (`caplog` at DEBUG) and in the red run `red/plugin-body-logged.txt`.

## Round 2 (PR #29 review fixes)

Each fix has a test that fails without it. The red runs, with the fix reverted, are kept in `red/round2-plugin.txt` (15 plugin cases) and `red/round2-app.txt` (6 engine cases and 4 CallFeedback cases).

| Item | Test | Without the fix |
|---|---|---|
| 1. "metadata:" is words; a data URI is still audio | `test_prose_with_data_colon_is_words_and_is_stored` (4 cases) and `test_a_data_uri_is_still_refused_as_audio` (5 cases) | 4 fail; the 5 refusal cases pass both ways and guard the narrowing |
| 2. A marker split by a pause, or said mid-sentence | `FeelTimelineTest`: 5 new timelines; `FeltOffTest` (3 tests) | 6 fail; "mid-sentence across a pause" passes both ways and guards the split rule |
| 3. No prompt after a failed call, nor hours later | `CallFeedbackTest`: "a call whose bot never answered…" and "the tap is asked for fifteen minutes…" | both fail |
| 4. Records fit under 64 KiB | `CallFeedbackTest`: the largest marker and the largest timings | both fail |
| 5. Unsafe JSON is 400 | `test_json_that_cant_be_read_safely_is_a_bad_request_not_a_crash` (6 cases) | all 6 fail: 500, or 201 with NaN stored |
| 6. Storage hardening | `test_the_timing_exemption_holds_only_inside_turns`, `test_prune_leaves_symlinks_and_other_names_alone`, `test_a_failed_write_leaks_no_file_descriptor` | all 3 fail |
| 7. Daily quota | `test_past_the_daily_quota_…`, `test_the_quota_is_per_day` | both fail |

Green runs on `7f62c33`:

| Run | Result |
|---|---|
| `:call:test :speech:test :app:testDebugUnitTest` | 546 tests, 0 failed (93, 12, 441) |
| `assembleDebug` | built |
| `plugin/test.sh` on the Mac | 353 passed, 1 skipped |
| `plugin/test.sh` on bjslab, with Hermes Agent, through `cockpit resources run` | 354 passed (job `rj-20261214-001320-6fa036`); scratch folder removed |

## Device recipes

All three need this PR's plugin on the live gateway (merged and deployed by a merge agent, which installs from `main`), and the branch or main APK on the phone. On bjslab, from a checkout of the commit:

```sh
export ANDROID_HOME=/home/admin/android-sdk
cockpit resources run --profile local-small -- app/build.sh assembleDebug
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/install-on-phone.sh app/app/build/outputs/apk/debug/app-debug.apk
day=$(date -u +%F)
store=~/.hermes/plugin-data/cockpit/feedback
```

Hold the phone lock for every `adb` step, keep media volume at 0, and note the records' ids in the ticket.

### A. The tap after a call (criterion 1)

The dialog needs the screen, so the phone must be unlocked.

```sh
adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
  -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto
adb logcat -d -s RadioCall | tail      # wait for the call to be ready (models loaded)
adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
  -a dev.burooj.cockpitradio.action.END_CALL
adb shell am start -n dev.burooj.cockpitradio/.MainActivity
adb shell uiautomator dump /sdcard/ui.xml && adb pull /sdcard/ui.xml /tmp/ui.xml
grep -o 'text="Felt off"[^>]*bounds="[^"]*"' /tmp/ui.xml   # tap the centre of those bounds:
adb shell input tap X Y
adb logcat -d -s RadioFeel | tail      # "feedback: the tap record reached the backend"
python3 plugin/feedback-report.py --since "$day"   # felt off 1, under the call's arrangement
ls -l "$store/$day"                    # -rw------- files
```

Pass: one `tap` record with `"felt": "off"`, `bot: otto`, and `settings` matching the Feel page (`hands_free`, `end_of_turn`, `voice_engine` …).

### B. "Radio, that felt off" during a call (criterion 2)

Burooj can simply say it in a call. Over ADB, with synthetic speech (never Burooj's voice), a debug call plays a WAV in place of the microphone; `proof_feedback` lets that dry-run call send its feedback (it still never sends a turn to the bot):

```sh
mkdir -p /tmp/feel-marker && uv run --with kokoro-onnx --with scipy python -I - <<'EOF'
import wave, numpy as np
from kokoro_onnx import Kokoro
from scipy.signal import resample_poly
k = Kokoro("kokoro-v1.0.onnx", "voices-v1.0.bin")
for name, text in [("01-ask.wav", "What's on my list for today?"), ("02-marker.wav", "Radio, that felt off.")]:
    pcm, rate = k.create(text, voice="am_michael", speed=1.0, lang="en-us")
    pcm = resample_poly(np.concatenate([pcm, np.zeros(rate * 2)]), 16000, rate)
    with wave.open(f"/tmp/feel-marker/{name}", "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
        w.writeframes((np.clip(pcm, -1, 1) * 32767).astype("<i2").tobytes())
EOF
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/push-private-files.sh /tmp/feel-marker feelproof_marker
adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
  -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto \
  --es proof_audio feelproof_marker --ez proof_feedback true --ez proof_skip_own_voice true   # T-347: else, with Burooj enrolled, the gate drops the synthetic voice
adb logcat -d -s RadioCall | grep -E 'marked: that felt off|feedback:'
python3 plugin/feedback-report.py --since "$day" --show-transcripts   # read on bjslab only
```

Pass: one `marker` record whose transcript holds "What's on my list for today?" and not "felt off", with the call's settings. Then delete `files/feelproof_marker` on the phone (`run-as dev.burooj.cockpitradio rm -rf files/feelproof_marker`).

### C. Timings (criterion 3)

A real call with at least one answered turn: Burooj calls a bot and asks something, or an agent does with speech played to the phone's microphone. Then:

```sh
adb logcat -d -s RadioTurnTiming | grep turn-timing   # endOfTurnMs=… firstAudioMs=… outcome=Spoken
python3 plugin/feedback-report.py --since "$day"       # end of turn and first audio: median, p90
plugin/proof/feedback-no-audio.sh "$store"             # criterion 4 on the live store: "no audio"
```

Pass: a `timings` record for the call with each turn's `end_of_turn_ms` and `first_audio_ms`, and the no-audio check prints `no audio`.

## Not checked

- The keyword spotter hearing the marker: the bundle on the phone was built before the phrase was added. Until it is rebuilt and pushed (`app/models/kws/build-bundle.sh`, T-213's recipe), the marker counts from the transcript alone, which the timeline tests cover.
- The Feel page and the dialog on the phone's screen (drawn only under Robolectric here; no screenshot tests, per the spec).
