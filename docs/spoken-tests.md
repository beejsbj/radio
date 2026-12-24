# Spoken Phone Tests

`tools/spoken-tests.py` plays spoken lines from the Mac's speaker to the Galaxy S10 (`SM-G973W`), lets Radio listen through its real microphone pipeline, checks the phone's real state afterward, and puts both the Mac and the phone back as they were.

Two engines can answer:

- `--engine fake` (default): a stand-in for Radio's understanding, with Radio's real voice and phone tools.
- `--engine command`: Command mode itself, with its own talk button, model, questions and answers.

No quiet-room rule, calibration step, or time slot is required. Each spoken run starts with a throwaway warm-up phrase so a lost first phrase doesn't poison script 1.

## How to run it

Build the debug Radio APK and the two tiny standalone test apps once (using the shared Gradle lock on the Mac):

```bash
ANDROID_HOME=~/Library/Android/sdk lockf -k -t 5400 ~/.cache/cockpit-radio/gradle.lock \
  ./gradlew --no-daemon --max-workers=4 -Dorg.gradle.jvmargs=-Xmx3g \
  assembleGmsDebug :spoken-test-app:assembleAlphaDebug :spoken-test-app:assembleBetaDebug
```

Then run (fake engine):

```bash
# List all 12 scripts and which ones are ready vs waiting
python3 tools/spoken-tests.py --list

# Run the ready scripts (1, 2, 3, 10) against the fake engine using real phone tools
python3 tools/spoken-tests.py --scripts 1,2,3,10 --install --mac-volume 70

# Silent run (no speech played from the Mac; nothing should happen on the phone)
python3 tools/spoken-tests.py --silent --silent-seconds 15

# Prove verification catches a broken tool (lies and claims success without acting)
python3 tools/spoken-tests.py --scripts 1 --break-tool open_app --mac-volume 70
python3 tools/spoken-tests.py --scripts 3 --break-tool type_append_text --mac-volume 70

# Recover saved settings/test apps if a run was ever hard-killed with SIGKILL
python3 tools/spoken-tests.py --restore
```

The runner automatically takes the phone lock **once** through `tools/with-phone.sh`, finds the S10 by model (`SM-G973W`, preferring USB, then wireless TLS, then wireless TCP when duplicate transports point to the same device) without printing its serial, refuses any other phone, installs APKs via `adb push` + `pm install -r -d` (avoids wireless ADB streaming stalls), always removes `spoken-test-app` (`Pine Note` and `Pine Notes`), turns Play Protect's check of adb installs off for the run (a new test APK otherwise waits on an on-screen question), and restores Mac volume, phone volume, screen timeout, stay-on setting, accessibility services, notification listeners, and temp files on exit, failure, Ctrl-C, `SIGTERM` or a closed terminal. A stopped run gets 25 seconds from `with-phone.sh` to do that, and the lock is held until it has. If the connection to the lock host drops, it gets 10 seconds, without the lock. It uses plain `adb` only and never leaves an `agent-device` session open. If a run is hard-killed with `SIGKILL` or interrupted mid-`pm install`, `--restore` finishes restoring from `~/.cache/cockpit-radio/spoken-tests/active-restore.json`. That file is deleted only once every setting is back. While it exists, the next run restores from it before doing anything else. If the file is damaged, nothing is restored and the run says so.

A run starts only once every setting it may change has been read. If one can't be, it stops with nothing changed.

## Command mode

```bash
# The runner's own scripts on Command mode. Script 6 still waits.
python3 tools/spoken-tests.py --engine command --scripts 1,2,3,4,5,10 --install --mac-volume 70

# The two rounds for Command mode: one with the hosted model, one with nothing but the phone's own rules
python3 tools/spoken-tests.py --engine command --scripts-file tools/spoken-tests/command-round-1.json --install --mac-volume 70
python3 tools/spoken-tests.py --engine command --scripts-file tools/spoken-tests/command-round-2.json --offline --mac-volume 70
```

- The hosted model needs `RADIO_MODEL_SERVICE_URL` (an address on the Mac that leads to the model service, a tunnel for one) and `RADIO_MODEL_SERVICE_KEY` (Radio's own key for it). The runner lets the phone reach that port until the run ends. Without the first, Radio uses the address it already has. No provider's key is involved.
- `--offline` leaves only the phone's own rules. A run stops before the first line if the wrong kind of model answers.
- `--typed` sends the lines as text, without a sound. That tests everything but hearing and speaking.
- `--mac-volume` and all that is put back afterwards work as with the fake engine.

Nothing can be sent to a real person:

- Before every line, the runner counts the notifications of other apps that can be answered. If there is one, it stops the run and says nothing. It doesn't say whose they are. Dismiss them on the phone and start again.
- A line that answers a question, such as "yes", names what has to be in that question (`answers`). It is only said when Radio is asking exactly that.
- A question that a script left open is cancelled before the next one.

## Before a script runs

The runner wakes the phone, dismisses the swipe lock screen and waits for Radio's accessibility service to connect. If the phone stays locked (a PIN, say) or the service doesn't connect, every selected script is reported `NOT_RUN` and nothing is spoken.

Every tool call carries an ID that is new for each run. Radio runs an ID once and answers a repeat from its record, so an engine that reuses IDs sees "done" for something that never happened.

Another tool's screen-reading helper (an `agent-device` session left open, for one) shuts Radio's accessibility service out while it runs. Close your own session before a run.

## How to add a script

Add one JSON file to `tools/spoken-tests/scripts/` (named `NN-short-name.json`). Each file defines:

- `id`, `name`, `description`
- `status`: `"ready"` or `"waiting"`
- `waiting_for`: `null` when ready, or the issue number (for example `"#113"`) when waiting
- `exact_words`: `true` when the exact spoken wording must match (for example typing into a field)
- `timeout_s`: no new line is played after this many seconds, and a script with lines left over fails. A step already under way can run past it
- `engines`: which engines can do it, when that isn't all of them (for example `["command"]`)
- `setup`: actions before speaking (`go_home`, `reset_test_apps`, `open_text_field`, `post_notification`)
- `turns`: spoken lines (`say`, optional `voice`, optional `pause_after_s`, optional `expected_text`). For Command mode also `asks`, whether Radio has to end this turn with a question, and `answers`, words that have to be in the question this line answers
- `verify`: real phone-state checks (`foreground_is`, `foreground_not_in`, `test_app_not_opened`, `field_text_exact`, `send_count`, `notification_present`, `battery_reply_matches_phone`, `reply_asks_question`, `reply_contains_any`, `reply_contains`, `reply_not_contains`, `reply_reports_not_found`, `no_tool_ran`). With Command mode also `replies_sent`, who got which words from the test app, and `screen_shows`, words that have to be on the screen (`"a|b"` is either of the two)

`--scripts-file` runs a file with a list of scripts instead of these twelve.

Waiting scripts are always reported as `NOT_RUN`, never `PASS`.

## What the report means

Reports are written to an untracked local file under `~/.cache/cockpit-radio/spoken-tests/` (never inside the repo and never to logcat). Each script reports two separate signals:

- **`heard_wrong`**: whether speech recognition missed words compared to what the Mac spoke (with `first_word_ok` and word edit distance per turn).
- **`did_wrong`**: whether the phone's real state failed any `verify` check (foreground app, test field text, Send count, notification existence, or real battery level). Radio's own reply is never trusted as proof of an action.

A reply counts only if Radio's voice finished speaking it. One that failed, stopped or timed out fails the script (`reply_spoken`).

Verdicts:

- `PASS`: real phone state passed all checks (and exact payload matched for `exact_words` scripts).
- `FAIL_HEARD_WRONG`: real state checks passed, but an `exact_words` script did not match the exact spoken wording.
- `FAIL_DID_WRONG`: the words were heard exactly and at least one real phone-state check failed.
- `FAIL_HEARD_AND_DID_WRONG`: words were misheard and a check failed. The mishearing is the likely cause.
- `FAIL_HEARD_SPEECH`: only for a silent run. Nothing changed on the phone, but Radio heard words in the room.
- `FAIL_NOT_PROVEN`: the run can't tell. The phone dropped, Radio stopped listening, or some state couldn't be read. In a silent run, also when the microphone wasn't reading sound the whole time.
- `NOT_RUN`: the script is waiting on another issue, this engine can't do it, or the run stopped before reaching it. The report gives the reason.

When the phone or Radio's voice is lost, the run stops there and the scripts left are `NOT_RUN`. The report names the Radio build it tested (version and install time).

## Privacy rules built into the runner

- Reads only Radio's own logcat tags (`RadioVoiceDebug`, `RadioVoiceIn`, `RadioVoiceOut`, `RadioFakeEngine`).
- Maps foreground apps strictly to an allow-list (`clock`, `radio`, `pine_note`, `pine_notes`, a few screens of the phone itself such as `home_screen`, or `other_app`).
- Parses notifications only for the test app package `dev.burooj.radiospokentest.alpha`. Those of other apps are only counted, when they can be answered.
- Reads the screen of other apps only to look for the words of a `screen_shows` check, and keeps nothing but whether they were there.
- Uses only invented senders and messages, and invented apps wherever something is typed, tapped or answered.
- Deletes temp report files from Radio's `filesDir` immediately after reading them.
