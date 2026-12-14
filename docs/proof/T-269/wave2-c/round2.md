# #53 round 2: both reviews, finding → fix → proof

Reviews: Sonnet (https://github.com/beejsbj/cockpit-radio/pull/53#pullrequestreview-6335476408) and the Opus stand-in
(https://github.com/beejsbj/cockpit-radio/pull/53#pullrequestreview-6335848664), both of 1315f25, both "not ready".
Fixed on `t-269-wave2-c` from 22c7cb0. Red runs: `red-77085a2.txt` (Sonnet's findings) and `red-4d12389.txt` (Opus's).

| Finding | Fix | Commit | Proof |
|---|---|---|---|
| **S-B1 / O-2** An updated 0.1.41 phone shows every stored reply as unread until the bot list loads | Schema 4: `migrate()` marks each stored conversation read up to its newest reply, and every stored bot read | b13e54b | `a 0_1_41 database keeps everything it holds…` (rows, outbox, attachment, sync progress, heard replies survive; version 4; unread 0 before any fetch; a later reply counts 1). Red at 77085a2, green at 97ac861 |
| **S-B2 / O-1** The offline home never recovers | Backoff retries (5 s doubling to 160 s, then stop); a reconnect, `ON_START` and a tap on the pill retry at once; a retry keeps what is on screen | 5c292d3, 6f7032d | `RadioViewModelBotsTest` (4 tests), `the offline pill on the home tries again when tapped`. Red at 77085a2, green at 97ac861 |
| **S-N1** Unread only reflects what the phone stored | Kept; decision 6 in the PR body text below, with the later fix (count from push metadata) | — | — |
| **S-N2 / O-7** Nothing tests marking read on open and close | Test added | 77085a2 | `opening a conversation marks it read, and closing it marks what arrived while it was open`; passes before and after (a guard: either markRead removed fails it) |
| **S-N3** Accent 4.27 on the row, 4.44 for text on it; no test | `withAccent` tones against every surface and its own text; the row computes it once | 78b7966, 6f7032d | `ThemeTest` sweep (14 names, extremes, greys, 120 hues × tones, both palettes). Red at 77085a2 (red 4.27 on surfaceContainer), green at 97ac861 |
| **S-N4** White on light, black on dark: the face vanishes | `faceFill` tones the body only to 1.5 from page and row; Threebot's colours untouched; shortcut marker removed | 78b7966 | `ThemeTest` face sweep (red: white 1.06), `Threebot's own colours are left as they are` |
| **S-N5** Row read twice; faces had no name | Row is one node: name, presence, what is new; a face alone says name and state; faces beside their name are decorative | 6f7032d, 78b7966, 8b48a07 | `BotListSemanticsTest` (3). Red at 77085a2, green at 97ac861. Not tried with TalkBack |
| **S-N6 / O-8** Faces allocate per frame and redraw at the display rate | No per-frame allocation; a calm face rests 24 ms between frames (chosen: park, not a fixed fps) | 78b7966 | The full lane; not measured on the phone |
| **S-N7 / O-9** KDoc, notices hash, `now`, empty face | KDoc moved; hash de-duplicated; the home's clock ticks each minute; the empty face follows the presence | b13e54b, 6f7032d, 7b1f89a | `the empty state's face follows the presence…` (HeldPresenceTest) |
| **O-3** Status line not held; disagrees with the face | `rememberHeldPresence`, once per conversation screen, read by face, status line and empty face | fc1eca6 | `the face and the status line show the same held presence through a flicker`. Red at 4d12389 (a weak red: the tag was missing), green at 97ac861 |
| **O-4** First state held; previous bot's status shows; wall clock | First presence not held; monotonic clock; the hold steps until `wakeAt` is null; `close()` resets the stream status | fc1eca6, 7f2663f | 4 `BotPresenceTest`/`RadioViewModelBotsTest` tests. Red at 4d12389, green at 97ac861 |
| **O-5** "!" sticky and loud, even for a discard | Failed only for a `turn:`/`restart:` notice or a refused card; settles to Idle after 4 s until a new presence | fc1eca6 | 2 `BotPresenceTest` tests. Red at 4d12389, green at 97ac861 |
| **O-6** "Say hello" before the first catch-up | `Conversation.synced`; until then "Catching up with Rose…" (offline: "Nothing from Rose on this phone yet") | 7b1f89a | `a conversation counts as synced…` (BotSummaryTest), `a conversation never synced doesn't greet as new…`. Red at 4d12389, green at 97ac861 |
| **O-10** Call and share screens cut instead of fading | The last call and share are kept while their screen fades | d975de1 | Compiles in the lane; not tested (MainActivity's composition has no test) |

## Runs (Mac lane, fresh)

| Head | app | call | speech | assembleDebug |
|---|---|---|---|---|
| 8b48a07 (Sonnet's findings) | 654/654 | 161/161 | 17/17 | passed |
| 97ac861 (both reviews) | 663/663 | 161/161 (up to date: no change since 8b48a07) | 17/17 (up to date) | passed |

Two runs failed on my own test compile errors, then passed after one-line import fixes: bbb21e8 and 97ac861.

## PR body text for the port (not posted; the freeze)

Add to "Provisional decisions":
6. **Unread counts and "Needs you" reflect only what the phone stored** (review N1). The phone follows one conversation at a time, and a push draws a notification without writing to the store. So a bot that replied while Burooj was elsewhere shows nothing new on the home until he opens it (the notification does show it). The later fix is to count from push metadata: have a push write the bot's newest reply time, so the home can count it.
7. **The offline home retries by itself** with backoff, 5 s doubling to 160 s (about five minutes in all), then stops. After that, a reconnect, Radio coming to the front, or a tap on the pill asks again. Tune `BOT_RETRY_*` to change it.
8. **A face's body stands at least 1.5 from the page and the list row** (`FACE_CONTRAST`). White on light greys, black on dark lifts, and Threebot's own colours are untouched. Raise it for stronger faces.
9. **A calm face (idle, drowsy, asleep) rests 24 ms between frames.** It stops asking for frames rather than drawing at the display's rate. Remove the `delay` in `BotFace` to undo.
10. **A failed turn's "!" shows for 4 s** (`FAILED_SHOW_MS`), then the face settles; the notice in the conversation keeps saying it. A refused card answer counts as failed; Radio's own notes (a discard) don't.
11. **A conversation never caught up on says "Catching up with Rose…"**, not "Say hello"; offline, "Nothing from Rose on this phone yet".

Replace the "Skipped" items about the pale-colour shortcut and the pill with:
- Not measured on the phone: the faces' frame cost before and after N6.
- Not tested: the call and share screens' exit fade (MainActivity).
- Switching straight from one conversation to another doesn't mark the first read (`close` returns early); a process killed with a conversation open skips the mark made on close. Both from the Opus review, neither fixed.
