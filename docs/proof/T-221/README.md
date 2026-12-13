# T-221 proof: replies reach Burooj through his own ntfy server

Builds on T-228 (merged as `97e0039`): the inline reply goes through the outbox, so its worker sends it with Radio closed.

This is the second version, after two independent reviews of #9 said "not ready". What changed, and the proof for each, is under "Review fixes" below; "Red, then green" and "Plugin tests" below are the first version's numbers, kept as the record; "Review fixes" has the current ones.

## Acceptance criteria and where each stands

| # | Criterion | Check | Result |
|---|---|---|---|
| 1 | A plugin test shows a new reply is published to ntfy for a registered device | `plugin/cockpit/tests/test_push.py::test_a_new_reply_is_published_to_the_registered_devices_topic` (and the rest of that file: the ciphertext check, size after escaping, revoked devices), plus an adapter-level test through the real Hermes adapter (`test_adapter_hermes.py`) | passed (see "Plugin tests") |
| 1b | The same, against the real server with the real token, no gateway and no phone | `plugin/proof/ntfy-publish-check.sh` | passed: `published to ntfy: True (260 encrypted bytes)` (`ntfy-publish-check.txt`; the check encrypts to a throwaway key before publishing) |
| 2 | Radio swiped away, screen off 15 min, an Otto reply gives a notification with his face (screenshot) | the publish half is criterion 1b. The notification half is `ReplyNotifierTest`, `PushHandlerTest` (Robolectric) | publish: **passed**. On the phone: **not run: no ADB (phone off Wi-Fi)** (recipe below) |
| 3 | An inline reply puts the reply in Otto's conversation | `InlineReplyTest` (the reply is queued in that bot's conversation, handed to the T-228 worker, and shown in the notification) | unit: **passed**. On the phone: **not run: no ADB (phone off Wi-Fi)** |
| 4 | Onboarding links to both settings screens (screenshot) | `SettingsLinksTest`, `SetupScreenTest` (both battery settings and Samsung's Never sleeping apps, for Radio and for ntfy), and a layout picture below | unit: **passed**. Screenshot on the phone: **not run: no ADB (phone off Wi-Fi)** |

![the setup screen as Robolectric draws it](setup-screen-robolectric.png)

That picture is Robolectric's drawing of the setup screen on a tall viewport, written by a test (`the screen draws, for a look at the layout`). It is not the phone, and says nothing about how Samsung's own screens look or whether this phone's intents resolve. That is what the phone run is for.

## Red, then green

- App: `unit-tests-red.txt` (the same tests against a tree with the push feature stubbed out, `red-stubs.diff`): 29 of 114 failed, each for the stated reason (nothing notified, payload not read, registration not sent, link intents unresolved, setup screen without the battery links, open conversation not tracked). `unit-tests-green.txt`: 115 tests (the 114 plus the layout-picture test), 0 failed.
- Plugin: `plugin-tests-red.txt`: 11 of 14 new push tests failed against stubs (3 passed because they assert things stubs also satisfy: e.g. that nothing is published for an unregistered device). Green: see below.

## Review fixes (#9's two reviews)

Red then green, each for the stated reason. Red runs use a copy of the tree with the old behaviour put back (`review-fixes-red-stubs.diff` for the app; the plugin's stubbed copy for the plugin), so a test is red because the behaviour is missing, not because the code does not compile.

| Finding | Fix | Proof |
|---|---|---|
| Opus: 4,096-byte limit must hold after escaping and encryption | the JSON is cut until it fits 3,993 bytes (the most RFC 8291 can encrypt into 4,096), counting escapes; the push says `"truncated": true` | `test_push.py`: a 200-line code reply, `"`×6000, `\`×6000, `"a\n"`×3000, `é`, emoji, 100k `a`: all ≤ 4,096 encrypted and valid JSON. Red: `AssertionError: 4398` |
| Opus: a revoked key keeps getting pushes | the notifier asks the key store whether the device is still active; revoked devices are skipped | `test_push.py`: revoked device gets nothing. Red: it was pushed |
| Decision 22: encrypt the pushes | RFC 8291 in `plugin/cockpit/webpush.py` (`cryptography`, already in the Hermes venv); the app sends the connector's `p256dh` and `auth` with `PUT /push`; the connector decrypts; the app never shows a push with `decrypted == false` | `test_push.py`: ciphertext reaching ntfy contains none of the reply's words; an independent decrypt in the test reads it; the RFC 8291 section 5 worked example matches byte for byte; a keyless registration is never sent in the clear. App: `PushHandlerTest`, `RadioPushServiceTest` |
| Opus: no retry on ntfy failure | 5xx, 429 and connection errors retried twice (1 s, 4 s); 404/410 drops the registration | `test_push.py` |
| Hydrogen: bot faces on pushes while Radio is closed (unawaited coroutine; stale Person icon) | no coroutine: `PushFollowUpWorker` (WorkManager, needs network) fetches the face and redraws with a new `Person` carrying it; faces are also fetched when the bot list loads | `PushFollowUpWorkerTest`: both messages carry the picture's pixels after the job (red: still the letter), `PushHandlerTest` |
| Hydrogen: setup screen does not update after async registration | the screen listens to Radio's own push settings and redraws when they change | `RadioPushServiceTest` (the watcher fires when the address arrives). Not a screen test: see shortcut below |
| Opus: long replies | the push carries the start and `truncated`; the worker fetches the full text from `history` by `message_id` and replaces the message in place, without alerting again (Android clips a notification's message at 1,024 characters; the conversation has all of it) | `PushFollowUpWorkerTest` |
| Opus: registration drift | re-registered each time Radio starts and when address or keys change; a late answer for an old address no longer marks the new one registered; ntfy dropping Radio is told to the backend by a job that retries | `PushRegistrationWorkerTest` (red: stale answer marked the new address registered) |
| Opus: criterion 3 recipe needs an id the app never logs | the inline reply's `client_message_id` (not its words) is logged under `CockpitRadioPush` | `InlineReplyTest` (distinct ids, handed back) |
| Hydrogen: Samsung component that cannot resolve; group summary | removed | `SettingsLinksTest`, `ReplyNotifierTest` |

Results:

- App: `review-fixes-app-red.txt`: 15 of 142 failed against the stubbed tree, each in a test named for one of the rows above. `review-fixes-app-green.txt`: **142 tests, 0 failed** at the final commit (JDK 17, `radio-mac-gradle`).
- Plugin: `review-fixes-plugin-red.txt`: 14 failed against the old behaviour (e.g. `assert None == 'aes128gcm'`, `4398`, a revoked device pushed, RFC vector mismatch). Green: **88 passed, 0 skipped** on bjslab including the Hermes adapter tests (`review-fixes-plugin-green-bjslab.txt`).
- Against the real ntfy server: `ntfy-publish-check.txt`.

Deferred, with their markers in code:

- `shortcut: no de-dupe of a push by message_id on arrival` (`PushHandler`): ntfy delivers once; a redelivery would add the message twice to the notification. Upgrade if it is seen.
- `shortcut: SetupScreen redraw is tested at the settings watcher, not through MainActivity` : the activity wiring is three lines (`DisposableEffect` + `watch`); a compose test of it needs a full activity.
- `shortcut: Samsung "Never sleeping apps" has no direct link on Android 11+` (`SettingsLinks`): falls back to Android's battery list.

## Re-check fixes (the second round of reviews, on `4b28c0b`)

Both re-checks agreed on one blocker; everything else they confirmed fixed, and the crypto decrypts with the connector's own Tink code.

| Finding | Result |
|---|---|
| **Blocking** (both): a registration is keyed by device id only, so `issue` after `revoke` under the same id resumes pushes to the lost phone's topic, encrypted to its keys | **fixed**: a registration stores the hash of the key that made it; it receives pushes only while that key is active, and a registration whose key is revoked is dropped. A registration with no hash gets nothing. Tests: `test_a_new_key_under_the_same_device_id_does_not_inherit_the_lost_phones_topic` (the reviews' re-issue case, and the new phone then registering and receiving only on its own topic), `test_revoke_then_issue_the_same_id…`, `test_a_registration_that_does_not_say_which_key_made_it_gets_nothing`, `test_the_registration_the_app_sends_is_bound_to_the_key_that_sent_it`. Red: the lost phone's topic got a push |
| Hydrogen 2: `b64d` not strict | **fixed**: exactly `[A-Za-z0-9_-]+` (`test_keys_that_are_not_exactly_base64url_are_refused`; red: `accepted '…!!!!'`) |
| Hydrogen 4: workers swallow `CancellationException` | **fixed** in both workers (two tests; red: the cancellation was caught and retried) |
| Hydrogen 3: face not redrawn when the truncated fetch retries | **fixed**: the face is drawn as soon as it is fetched, before the text is asked for (`the face is drawn at once even when the rest…`) |
| Hydrogen 5 / Opus 4: read-modify-post races | **fixed**: one lock around the notifier's read-and-post (`replies arriving at once on different threads…`; red without the lock: a reply was overwritten) |
| Opus 2: padding | **fixed**: zero-padded to a multiple of 256 bytes, never past 4,096. Tested in the plugin, and against the phone's own decrypter: `tink-interop/` (`H.java` and its output) decrypts 8 of 8 padded messages with the connector's bundled `WebPushHybridDecrypt`, hashes matching, including exactly 4,096 bytes |
| Opus 3: live check never sends a full-size message | **fixed**: `ntfy-publish-check.sh` also publishes a 4,096-byte push to the throwaway topic. Result: `published a full-size push: True (4096 encrypted bytes)`. (ntfy answers 200 even if it clips; the write-only token can't read the topic back, so that clipping would show only on a phone.) |

Results: app `recheck-fixes-app-red.txt` 5 of 146 failed against a copy with those behaviours put back; `recheck-fixes-app-green.txt` **149 tests (146 app + 3 speech), 0 failed**. Plugin `recheck-fixes-plugin-red.txt` 5 of 31 push tests failed against the old behaviour; **94 passed, 0 skipped on bjslab** (`recheck-fixes-plugin-green-bjslab.txt`).

## Last review round (both re-checks of `b1ee298` say ready to land)

Four non-blocking findings, fixed in the commit after the merge of main.

| Finding | Result |
|---|---|
| Opus 1: a registration made under `4b28c0b` has no key hash, so the first reply after deploy drops it | **deploy note**, no code (a hash-less registration is dropped on purpose; see the table above): **after deploy, open Radio once so it registers again.** Until it does, that phone gets no push |
| Opus 2: nothing covers the adapter's own notifier wiring | **fixed**: `test_the_adapter_wires_its_own_push_notifier_and_a_reply_reaches_the_registered_phone` builds a real `CockpitAdapter` from config (`ntfy_base_url`, token from the environment), with no notifier swapped in, and checks one decrypted push to the right phone and none to a revoked key's. Red with `is_active` broken and red with the hub listener removed: `adapter-wiring-red-green-bjslab.txt` (that run is also the 115 passed, 0 skipped suite on bjslab) |
| Hydrogen 1: `PUT /push` does not re-check the key after reading the body | **fixed**: after the body arrives, a key that is no longer active gets 401 and writes nothing (`test_a_registration_stalled_while_its_key_is_replaced…`: the PUT's body is held back while the key is replaced and the new phone registers; red: 200, and the old phone's registration overwrote the new one) |
| Hydrogen 2: a `key_sha256` that is not a string raises in `compare_digest` | **fixed**: treated as missing, so the row is dropped and the other devices still get their push (`test_a_registry_row_whose_key_hash_is_not_a_string…`; red: `TypeError`, and the other device's push was lost) |

Red runs: `last-round-plugin-red.txt` (the two plugin fixes, 2 of 33 push tests fail against the old code) and `adapter-wiring-red-green-bjslab.txt`. Merge of main verified separately: app + speech **215 tests, 0 failed**, `assembleDebug` built (Mac-signed, not installed), plugin **112 passed on bjslab** at the merge commit.

**Deploy notes.** After deploy, open Radio once so it registers again. (Only phones that registered under `4b28c0b` or earlier are affected; a phone that registers after the deploy is bound to its key.)

## Plugin tests

(The numbers below are from the first version; the current ones are under "Review fixes".)

- Hermes-free (Mac, Python 3.12): 59 passed, 17 skipped.
- Hermes-dependent (bjslab, `cockpit resources run --profile local-small -- plugin/test.sh`): **76 passed, 0 skipped** (`plugin-tests-green-bjslab.txt`), including the Hermes adapter tests: a real adapter's finished reply is published to the registered device, and bots with an avatar get a `face_url` that serves it. (An earlier attempt was deferred by the queue behind other workers' jobs and ran nothing; this is the run that counts.)

## What was changed outside the repository (reversible; also on the ticket)

- **ntfy server (`ntfy.burooj.dev`, Burooj's own):** created user `cockpit-radio` (role user) with write-only access on topic pattern `up*`, and one token. Stored in Bitwarden as `NTFY_COCKPIT_RADIO_TOKEN` (secret id `<bitwarden id>`). The token was never printed or written to a file. Checked: it can't write `agents` (403), anonymous can't write an `up` topic (403), it can write an `up…` topic (200). One test message was left in the ntfy cache and expires within 24 hours, along with the one `ntfy-publish-check.sh` posts. Undo: `docker exec <ntfy container> ntfy user del cockpit-radio` and delete the Bitwarden secret (`plugin/provision-ntfy.sh` shows the commands).
- **Nothing else.** The live gateway was not touched (no install, no restart), the phone was not touched (no install, no setting changed), and nothing was sent to Otto.

## Phone recipes (not run)

Needs: Burooj's say-so (his phone, his gateway), the phone locked for criterion 2's screen-off wait, and his ntfy app's **Default server** set to `https://ntfy.burooj.dev` (the plugin refuses addresses on any other server, and ntfy's default is `ntfy.sh`).

0. Radio is registered with keys now: after "Use ntfy", `…PUSH_STATUS` should log `registered=true keys=true`. An ntfy build that gives no keys is refused, and the setup screen says so.
1. Build the branch's debug APK (`radio-mac-gradle <worktree> assembleDebug`, or Daytona), signed with bjslab's debug key, and install it over Radio (`adb install -r`, data kept).
2. Put the branch plugin on the live gateway, once, and restore main afterwards: under `flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock`, `plugin/install.sh`, then `plugin/restart-gateway.sh T-221 "publish proof"` (restarts only an idle gateway). Afterwards install main's plugin the same way.
3. Silent channel, so nothing rings: `adb shell am broadcast -n dev.burooj.cockpitradio/.DebugPushReceiver -a dev.burooj.cockpitradio.action.PUSH_SET_QUIET --ez quiet true`.
4. Register: open Radio > Notifications, allow notifications, press Use ntfy (or `…PUSH_REGISTER`); `…PUSH_STATUS` should log `registered=true` in logcat tag `CockpitRadioDebug`.
5. Criterion 2: `adb shell am kill dev.burooj.cockpitradio` (this kills the process but is not a swipe-away: a swipe also removes the task, which is what the test is about; do it from the recents screen when the phone is yours to use), screen off, wait 15 minutes, then `plugin/proof/ask-bot.sh KEY_FILE otto "test from the T-221 proof, no reply needed"` (a throwaway message to Otto; never push real reply content as a test) (KEY_FILE: the device key file the script header describes). When Otto answers, wake the phone, pull the shade, screenshot: Otto's face should be on the notification.
6. Criterion 3: type in the notification's Reply box; `adb logcat -d -s CockpitRadioPush` shows `client_message_id=c_…`, and that id should be in Otto's history (`plugin/proof/history-check.sh`).
7. Criterion 4: Radio > Notifications; tap each of the four buttons for the battery and Never sleeping apps screens; screenshot each.

Undo for anything this changes on the phone: uninstall nothing (the debug build is the same package); set silent notifications back off in Radio > Notifications.
