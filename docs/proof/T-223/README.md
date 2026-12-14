# T-223 proof: attachments and Android's share menu

Every result below was observed in this session unless it says `not run`. The phone was off limits (no ADB: phone off Wi-Fi), so the two device proofs are `not run`, with the recipe to run them.

## Criteria

| Criterion | Proof | Result |
|---|---|---|
| Plugin takes an upload: size limit, allowed types, plain-error rejection, auth | `plugin/cockpit/tests/test_attachments.py` (30 tests, Hermes-free). Red first against a skeleton: `plugin-upload-red.txt` (multipart read as JSON, 400). | passed (also on bjslab, below) |
| The upload reaches the bot through Hermes Agent's platform message API, as Telegram's images do, with no core edit | `plugin/cockpit/tests/test_attachments_hermes.py` (7 tests against the real Hermes Agent on bjslab, including the gateway's own `_classify_inbound_media` and `_prepend_inbound_document_notes`). Switch-off (`_attach` replaced with `pass`): 5 failed, 2 passed (the two without attachments). `plugin-tests-bjslab-hermes-e9ed1c6.txt` | passed |
| The plugin's tests really test the limits | `mutation-check.py`: 15 mutations of limit/type/auth/privacy code, all turn a test red (`plugin-mutation-check.txt`) | passed |
| An attachment survives the outbox (bad signal, app restart), and the phone's copy goes once the backend has it | `app/.../store/AttachmentOutboxTest.kt` (6 tests). Red first against skeletons: `app-tests-red-skeleton.txt` (13 of 16 new tests failed for the right reasons) | passed |
| Share-intent parsing | `app/.../attachments/ShareIntentsTest.kt` (10 Robolectric tests), same red run | passed |
| App sends multipart, reads attachments in history and on the stream | `HermesBackendAttachmentTest.kt`, against the recorded fixtures | passed |
| Attach button, previews, remove, attachments in the conversation | `AttachmentsScreenTest.kt` (8), `RadioViewModelAttachmentTest.kt` (11), `AttachmentFilesTest`, `AttachmentPolicyTest`. Switch-off: `app-switch-off.txt` | passed |
| Whole change | `plugin/test.sh` (local 183 passed, 1 skipped; bjslab with real Hermes Agent 184 passed on merge commit 160af70, `plugin-tests-bjslab-hermes-final-160af70.txt`; later commits change only docs), `:app:testDebugUnitTest :call:test :speech:test` (432 tests, 0 failures), `assembleDebug` succeeds, merged manifest has the SEND and SEND_MULTIPLE filters | passed on the final commit |
| Privacy: no file contents or names in logs | `test_attachments.py` privacy test (caplog) and the plugin's logging reads in `attachments.py`; the app logs no attachment names | passed (plugin); app: by reading, no test |
| **Device:** a photo sent to Otto gets a reply describing it | Recipe A below. Plugin half proved by the Hermes-backed tests (photo becomes a `PHOTO` event whose image is in Hermes Agent's image cache and is classified by the gateway's own inbound step). A real vision reply needs the live Otto. | `not run: no ADB (phone off Wi-Fi)` |
| **Device:** sharing a link from Chrome into Rose puts it in her conversation | Recipe B below | `not run: no ADB (phone off Wi-Fi)` |

Not covered anywhere yet: the camera path and the system photo and file pickers on a real phone. Recipe C covers them. (The image rewrite is tested with Robolectric's native graphics, which uses Android's real decoders; a real phone's HEIC decoder is not.)

## Round 2 (review of 2788157)

| Finding | Fix | Proof |
|---|---|---|
| 1 file name in the log on a malformed part header | `_read_form` answers 400 and logs nothing | `test_attachments.py` malformed-header tests read `caplog.text` (tracebacks included); red first: `round2-plugin-form-red.txt` |
| 2 no cap on ignored parts | at most 12 parts; every body byte counts toward 40 MB | same file: padded-form and ignored-parts tests |
| 3 metadata kept on PNG/WebP/GIF, fail-open JPEG | `ImageScrubber` rewrites every still image, refuses on failure; animated GIF becomes its first frame | `ImageScrubberTest` (fixtures with a location marker in each format), `AndroidAttachmentStagerTest`; red first: `round2-app-image-share-red.txt` |
| 4 share target reads `file://` and Radio's own provider | `ShareIntents` drops them | `ShareIntentsTest` (3 new), same red file |
| 5 closing marker; what the bot is told | random closing line; types reported as text/plain | `test_attachments_hermes.py` (hostile file, JSON/XML/YAML/TOML, too-big text file) |

Round 2 final run on `24e5347`: plugin tests local 194 passed, 1 skipped; on bjslab with real Hermes Agent 195 passed (`plugin-tests-bjslab-hermes-round2-24e5347.txt`); `:app:testDebugUnitTest :call:test :speech:test` 445 tests, 0 failures; `assembleDebug` succeeds.

## Round 3 (review of aa0db65)

| Finding | Fix | Proof |
|---|---|---|
| 1 app test failed: delete hopped Main→IO→Main and raced `resetMain()` | `RadioViewModel` takes the IO dispatcher; `removeAttachment` launches on it directly (no `NonCancellable`); the test uses an unconfined test dispatcher and no polling | red: full `:app:testDebugUnitTest` failed twice on `aa0db65` (`round3/red-race-full1.log`, `-full2.log`: `TranscriptTest`, 389 tests, 1 failed). Green: 3 consecutive clean full runs (`round3/app-full-run1..3.log`: app 389, call 44, speech 12, 0 failures). One earlier run had an unrelated timeout in `HermesBackendTest`'s push test (`round3/flake-HermesBackendTest-push-timeout.log`); 6 clean reruns of that class alone did not reproduce it |
| 2 aiohttp warning with the raw `filename*` reached stderr | warnings from a part read are caught (each `next()` under a lock, since `catch_warnings` swaps process-wide state) and the form is a 400 "malformed" | `test_a_bad_content_disposition_is_...` × 6 (3 bad headers, first and later part) reading the warnings that escape, `capfd` and `caplog`; plus a test that overlapping bad forms leave the warning settings as they were. Red first: `round3/red-plugin-warning-and-413.txt` (7 failed) |
| 3 a field over the body's size was 400 | 413 `attachment_too_large` | same file |
| T-234 merged | `attachments` column goes through T-234's guarded ALTER | `test_two_starts_racing_to_add_the_attachments_column_neither_crashes`; red with an unguarded ALTER: `round3/red-history-attachments-race.txt` |

Round 3 final run on `b9b020f`: plugin tests local 205 passed, 1 skipped; bjslab with real Hermes Agent 206 passed (`plugin-tests-bjslab-hermes-round3.txt`, scratch folder named uniquely and removed); app/call/speech as above; `assembleDebug` OK (own run).

## Round 4 (re-checks of 58ee575, Opus and Hydrogen)

| Finding | Fix | Proof |
|---|---|---|
| Blocking: the form-header lock waited on a stalled client (19 to 29 s measured, hours on a dead phone) | no lock, no request-scoped `catch_warnings` around an `await`. aiohttp's two header-parameter warnings are switched off by two narrow `ignore` filters (installed at import and again when an app is built, because `catch_warnings` in a test run or a library discards one added meanwhile); `_part_identity` still sees a bad header with a `catch_warnings` that has no `await` in it and answers 400. Each form read has a 60 s limit (408 `request_timeout`) | `test_a_client_that_stalls_in_a_part_header_does_not_hold_up_another_upload` (a second upload within 1 s), `test_a_stalled_upload_is_dropped_...408`, `test_a_slow_upload_that_keeps_sending_is_not_dropped...`; red first (`round4/red-plugin.txt`) |
| Hydrogen: an unrelated warning must not be swallowed | same | `test_an_unrelated_warning_raised_while_a_form_is_being_read_still_reaches_stderr` (a subprocess with `-W always`); red against the lock design: stderr empty |
| A bad header still logs nothing | 6 in-process tests plus a subprocess run with `-W always` over every bad header, first and later part | `test_no_aiohttp_warning_about_a_header_reaches_stderr_even_with_every_warning_switched_on` (guard: passes before and after) |
| The round-3 concurrency test proved nothing | deleted, replaced by the two above and by `test_the_two_header_warnings_are_switched_off_by_exactly_two_narrow_filters` | |
| `_charset_` first part over 31 bytes: 500 | 400 "malformed" | `test_a_first_part_named_charset_that_is_too_long_is_a_400_not_a_crash`; red first |
| `main` moved (T-245, T-246) | merged, no conflicts | |

Round 4 final run on `c18e8ae`: plugin tests local 243 passed, 1 skipped; bjslab with real Hermes Agent (unique scratch clone, removed): `round4/plugin-tests-bjslab-hermes.txt`; `:app:testDebugUnitTest :call:test :speech:test` (390 + 44 + 12) 0 failures, `round4/app-full-run.log`; `assembleDebug` OK (own run).

## Round 5 (re-checks of f1a631b: both ready to land; the last round the tier allows)

`main` moved (T-229, #20): merged as its own commit, `f6ca2e1`, with the hunks resolved by hand listed in the PR comment. Round 5 is the commit after it.

| Finding | Fix | Proof |
|---|---|---|
| Hydrogen 1: `filename*=bogus-SECRET''%80` (a `LookupError`) and an empty `filename=` or `filename*0=` (an `IndexError`) from aiohttp's header parser gave a 500 and header text in the log | `LookupError` (which includes `IndexError`) is answered 400 "The attachment form is malformed." with nothing from the header kept | the three headers added to `BAD_DISPOSITIONS`: 6 in-process cases (first and later part) read `caplog`, `capfd` and escaped warnings for `SECRET`, and the `-W always` subprocess test now counts 2 x every bad header. Red first (`round5/red-1-round5-fixes.log`): each of the six failed with `500 == 400` (the traceback in the log ends `LookupError: unknown encoding: bogus-SECRET` or `IndexError: string index out of range`) |
| Opus 3, Hydrogen 2: a part that is itself `multipart/*` gave a 500 | `isinstance(part, BodyPartReader)` check, 400 | `test_a_nested_multipart_part_is_a_plain_400_not_a_crash`; red: `500 == 400` |
| Opus 5: any `RuntimeError` was called a malformed form | only aiohttp's "Invalid default charset" is; any other surfaces as a 500 | `test_an_unexpected_runtime_error_is_not_dressed_up_as_a_malformed_form`; red: `400 == 500` (the old catch swallowed it) |
| Opus 2: the contract's slow-client floor | said as it is: less than about one read's worth of bytes per 60 s is dropped; 408 row put in order; no whole-body deadline (T-251) | `docs/contract/v0.md` |
| Opus 6: honesty about two round-4 reds | see below | |

**What the round-4 red logs do and do not show.** `round4/red-plugin.txt` lists `FAILED` lines only, not reasons. Run against the round-3 code, `test_a_stalled_upload_is_dropped_...408` and `test_a_slow_upload_that_keeps_sending_is_not_dropped_...` went red only because round 3's `_read_form` had no `read_idle_seconds` parameter (a `TypeError`), not because the behaviour was missing. The 408 test does check the behaviour once the parameter exists; **the slow-upload test is a guard that cannot go red**: it passes with and without an idle limit that is per read, and fails only if the limit were made per upload. It proves nothing about the stall fix and is kept as a regression guard, nothing more. The red logs from round 5 on keep the failure reasons (`E` lines), not only the names.

## Recipes (for Burooj, or an agent he lets drive the phone)

Install the build of this branch (`app/install-on-phone.sh`, see `docs/dev.md`) and make sure the live plugin is this branch's (it arrives after merge, with `plugin/install.sh` and a gateway restart). Don't test attachments against a live bot before that: the plugin on bjslab today predates this change and does not take an attachment send.

**A. Photo to Otto gets a reply describing it.** Open Otto. Tap the paperclip, **Photo**, pick a picture of something plain (a mug, a lamp). A preview shows above the composer. Add "what is this?" and send. Expect the photo in your bubble within a second, then Otto's reply naming what is in the picture. Pass: the reply is about the picture. If Otto's model has no vision, the gateway uses the auxiliary vision model; a reply that says it cannot see the image is a failure to report, not a pass.

**B. Share a link from Chrome into Rose.** In Chrome open any page, **Share**, choose **Radio**. Pick **Rose** in the picker. Expect Rose's conversation open with the page title and link in the composer, nothing sent yet. Tap send. Expect it as your message in Rose's conversation. Pass: link present, once, in Rose's conversation only.

**C. Everything else on the device.**
1. Camera: paperclip, **Camera**, take a shot, accept. A preview appears. Send. The photo shows in the conversation.
2. File: paperclip, **File**, pick a PDF and a `.txt`. Both previews show with sizes. Send; both show as file chips.
3. Refusals: attach a video or a 25 MB file. Expect a red line in plain words and nothing attached.
4. Outbox: switch on airplane mode, send a photo to Otto (bubble says "Waiting for signal"), force-stop Radio, switch airplane mode off, open Radio. Expect the message to be delivered once and Otto to reply. Then `ls` the app's `files/outgoing` through `adb shell run-as dev.burooj.cockpitradio ls files/outgoing`: it should be empty.
5. Share an image from the gallery into a bot, and several images (SEND_MULTIPLE).
6. **`singleTask` side effects (review finding 7).** `singleTask` may clear what sits above Radio's main screen when Burooj comes back through the launcher icon or a reply notification. Check, each time starting from the screen named:
   - Camera: tap **Camera**, and while the camera is open pull down a notification (or tap Radio's launcher icon) and return. Expect the shot to come back, or a plain "cancelled" with nothing broken. Note which.
   - Update: start **Check for updates**, reach the system's install confirmation, leave through the launcher icon, then reopen Radio. Expect the updater to ask again, not to sit "installing" forever.
   - Share while open: with a conversation open, share a link from Chrome into Radio. Expect the picker over the open Radio, not a second Radio in the recents list.
7. **Hostile metadata, by eye.** Take a photo with location on, send it to a bot, then fetch it back (the app draws it from the backend) and run `exiftool` on the file the plugin stored (`~/.hermes/plugin-data/cockpit/uploads/a_*`, bjslab). Expect no GPS tags.
