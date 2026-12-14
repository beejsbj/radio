# T-251: attachment follow-ups

From Opus's reviews of #23 (T-223). Plugin tests on the Mac and on bjslab (scratch clone through `cockpit resources run`, deleted afterwards); Gradle on the Mac lane. No live gateway was touched, and no phone.

## What changed

| Item | Change |
|---|---|
| Orphan uploads (Opus 6) | `AttachmentStore.purge`, the retention sweep that also runs at start, now removes bytes with no note and notes with no bytes once they are older than an hour (a save takes milliseconds; a fresh file is left alone). |
| No disk cap (Opus 6) | Kept uploads are capped at 2 GB (`MAX_DISK_BYTES`). An upload over it is a plain `413 storage_full`, nothing stored. It is 413, not 5xx, because the phone retries any 5xx for ever (and re-uploads the files each time); expiry frees room. |
| Shallow type sniffing (Opus 8) | An image needs a real header with dimensions (PNG IHDR, JPEG start-of-frame, GIF screen descriptor, WebP VP8/VP8L/VP8X). A PDF starts with `%PDF-` at byte 0 and has `%%EOF` in the last kilobyte; HTML that mentions `%PDF-` is text. The contract says what is and isn't checked: bytes after an image's end are not looked at, and nothing is opened or unpacked. |
| Refused message's files (Opus 9) | A message marked not sent shows **Discard**, after a question ("Discard this message and its 3 files?", or just "Discard this message?" when it has none): it removes the message, its files **and the attachment rows that named them**, and leaves a line in the conversation ("…was discarded, with its files.", or no clause when there were none). Files are not discarded automatically, because Retry would then send the words without the files. Discard stays on every failed message, including ones Retry can fix: Burooj decides, and the question guards the tap. |
| Body deadline (Opus, #23 round 4, note 1) | The whole body gets 120 s, or Content-Length at 2 KB/s if longer; past that, the same 408. |
| Error catch too wide (note 3) | The 400 for a malformed form now wraps only aiohttp's parser calls (`reader.next()`, the part identity), so a bug of ours between them is a 500 with a traceback. |
| `heldAttachmentPaths()` untested (note 4) | A store test calls it on a fresh store and gets the held paths. |
| Not done (note 2) | `catch_warnings` across threads: a note, not a fix request. |

## Red, then green

Plugin, against main's `attachments.py` and `server.py` with the new tests: **13 failed, 72 passed**, each for its stated reason:
- the JPEG header + ZIP, four zero-dimension images, a headerless PNG and WebP, and a lossless/extended WebP check (all accepted: 202 where 415 is expected);
- HTML with `%PDF-` typed as `application/pdf`, and a `%PDF-` that is not first accepted;
- the partial-upload purge (`0 == 2`), the cap (five 202s, no 413), the body deadline (a 30-byte-every-0.3 s client is never dropped), and a `ValueError` in `clean_name` answered 400 instead of 500.

All green after: plugin **459 passed on bjslab, 458 passed + 1 skipped on the Mac**.

App, against main plus a stub `discardFailed = false` (main has no discard), with the new tests: `AttachmentOutboxTest` "a message refused for good can be discarded with its files…" and `ConversationScreenTest` "a message not sent can be discarded from the screen…" **fail** (the first at its `assertTrue(discardFailed)`, the second for want of a Discard button); the other ten tests pass. Green with the change: **app 573, call 150, speech 15, 0 failures; `assembleDebug` OK**.

The `heldAttachmentPaths` test and "only a message marked not sent can be discarded" pass on main too, by design: they pin behaviour that already held.

## Round 2 (Opus 6333336665, Haiku 6333425413, both "not ready" at 7ce0da4)

| Finding | Fix | Red on 7ce0da4 |
|---|---|---|
| **Blocker:** a JPEG-signed file of fill bytes (`FF D8 FF FF FF FF`) ran `_jpeg_ok` past its end: `IndexError`, a 500, retried for ever | The walk stops when the fill bytes reach the end. Any other failure in a header check is refused as not-a-photo (415) and logged without content, never raised | Seven cut-off JPEGs through the real upload handler: the two that ended in fill bytes answered 500 (the other five already 415, kept as the guard); the net test (a check that raises) 500; the fuzz test fails with `IndexError` |
| Fuzz | A committed, seeded test runs 11,000+ truncated, scrambled and signature-prefixed inputs through the checks themselves (not the net). A one-off run of 800,000 inputs on the fix raised nothing; the same run on 7ce0da4 raised 53 `IndexError`s and no other class | as above |
| Contract said no whole-body deadline | The Limits paragraph now describes both clocks (per read, and the whole body at 120 s or 2 KB/s) | doc |
| Discard left `attachment` rows (names) | `releaseDelivered` also deletes the rows of a message that is gone | `AttachmentOutboxTest` "…discarded with its files…" (a row for "secret-name.png" was left) |
| Discard was one tap; the note always said "with its files" | A confirm dialog (Cancel / Discard) naming the files; the note says "with its file(s)" only when there were files. Tests: both question texts, one file, cancel, confirm | 5 screen tests and 3 store tests failed before (8 of 18) |
| 413 promised "send it without the files" | The text says "Try again later." and the contract row says what the phone offers: Retry or Discard | doc/text |
| Cap check and write raced | `save` takes a lock around the check and the write (a `threading.Lock`: `save` runs in a worker thread) | two saves at once with a slowed check both succeeded |

Not changed, on purpose:
- **VP8X with a zero width or height:** it cannot be written. The chunk stores each dimension less one (24 bits), so the smallest canvas is 1 x 1; a zero field means one pixel. Nothing to refuse (Haiku 7).
- **The crafted 20 MB JPEG** (about 3 to 9 s of CPU in the check, off the event loop, key holders only) is accepted as a known cost. Capping the walk at 64 KB is the fix if it ever matters.
- **The 2 GiB cap is provisional**, a starting value, not a measured one.

## Not done / not checked

- The three recorded photo fixtures (`contract/fixtures/v0/*attachment*.json`) were re-recorded: the test photo now has real dimensions, so only its `size` (51 → 49) and `sha256` changed; the app's fixture test follows.
- The 2 GB cap is a guess at "far more than one person uses"; reversible by one constant.
- The device check of Discard on a real phone: `not run: no ADB` (the phone is another agent's tonight). Recipe: send a file over 20 MB, see "Not sent: …", tap **Discard**, see the notice and that the message is gone.
