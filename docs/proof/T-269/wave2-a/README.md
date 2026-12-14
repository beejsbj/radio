# T-269 wave 2, builder A: the conversation feed

Branch `t-269-wave2-a`, from `t-269-chat-slice-1` (PR #49) with `origin/main` and builder B's composer move (5209a3c) merged in.

## What changed, and where it came from

| What | Files | Source |
|---|---|---|
| A turn's tools fold into one row: "Working for 12s" with a sweep, then "Worked for 3m 12s". A tap opens the steps, each with its start time; a running step shows the loading shape, the failed turn's last step is red | `ui/feed/Feed.kt`, `ui/feed/FeedRows.kt` | T3 Code (MIT): `ThreadFeed.tsx` run fold, `thread-work-log.tsx`, `work-log-layout.tsx`, `work-shimmer-steps.ts`, `orchestrationTimingCopy.ts` |
| The living activity row: the bot's face with a mood (thinking, replying, waiting on Burooj) and one live line under a soft sweep, held 260 ms after the work ends | `ui/feed/Feed.kt` (`activityOf`), `ui/feed/FeedRows.kt` (`ActivityRow`, drawing builder C's `BotFace` with its `BotPresence`) | OpenBot idea 1, **from the clean-room description only** (ADR 0003). No OpenBot code was opened. |
| Jump to latest: a 44 dp button that slides in over 240 ms when Burooj is away from the end, with a selection haptic | `ui/ConversationScreen.kt` (`Messages`) | T3 Code: `floating-working-control.tsx` (size, timing) |
| Burooj's send is pinned under the top bar, with room below for the reply to grow into; the keyboard lifts the list only when it is at the end | `ui/ConversationScreen.kt` (`Messages`) | OpenBot's idea from the description, T3 Code's 16 dp pin |
| Approvals: the command without its shell wrapper and with `~` for home, one sentence on what allowing does. Questions: answer chips. A settled card shrinks to a one-line receipt that opens again on a tap | `ui/feed/CardText.kt`, `ui/feed/Cards.kt` | OpenBot idea 4 (description only); Threebot (MIT) `RequestReceipt.tsx`; T3 Code card sizes |
| Half-written italics, strike and links hold steady while a reply streams | `ui/markdown/StreamingMarkdown.kt`, `ui/markdown/Markdown.kt` | Threebot (MIT) `streamingMarkdown.ts`, inline part only: Radio's parser already holds fences, tables, bold and code |
| Call turns ("Said in a call") wear the quiet bubble | `ui/ConversationScreen.kt` | review of #49 |
| Messages carry their time and turn id from the store | `conversation/Transcript.kt`, `store/ConversationStore.kt` | |

## Screenshots

`ConversationScreenshotTest` writes these from `ConversationFixture` (fixed clock, 400×2600 dp):

- `light.png`, `dark.png`: a settled turn (its tools folded, its approval a receipt), a running tool, an open approval with the cleaned command, a question with chips, the activity row waiting on Burooj.
- `working-light.png`, `working-dark.png`: a bot at work, with the work log opened to its three steps and the activity row's live line.

Slice 1's pictures, `../slice-1/`, are the "before".

## Red first

The new tests were written with the code and run green first; red was then shown by mutating each feature in place (`red-mutants.diff`) and running the new tests on the Mac lane: 24 of 29 failed, each for its feature (`red-run.txt`). The five that stayed green guard what no mutant touched (duration copy, step titles, the activity row's words, complete Markdown unchanged, linear time). The activity-hold test first failed for the wrong reason (the fold mutant's cast), so it was run again with only the hold mutant; that result is at the end of `red-run.txt`.

## Proof still owed

- `proof: human`. Not run: it needs Burooj, and ADB can't reach the phone (it's off Wi-Fi). Recipe: install this branch's debug APK (`app/install-on-phone.sh`), open Otto, and send "list the files in /tmp, then tell me the biggest". Then check:
  - the work log ticks and then settles;
  - the activity row's face and line, and that the list doesn't jump when it leaves;
  - after scrolling up, Jump to latest appears and takes you back;
  - your next message pins under the top bar;
  - an approval shows its command cleanly, and once answered it shrinks to one line;
  - the keyboard leaves your reading position alone when you're scrolled up.

## Full lane

On head `c3ac2cc` (this branch with builder C's branch, #49's final head `96a0bad` and `origin/main` at `b821b74` merged), on the Mac lane:

- `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: BUILD SUCCESSFUL; 673 app tests, 161 call tests and 17 speech tests, with 0 failures and 0 skipped. The app tests ran fresh. `:call:test` and `:speech:testDebugUnitTest` were up to date from an earlier full run, which ran them green; no merge since touched those modules' inputs, since Gradle would otherwise have rerun them.
- Earlier heads were green too: `b0db89b` (654 app tests) and `5584627`.
- `assembleDebug`, as its own run: BUILD SUCCESSFUL.

One earlier full run (before C's merge) had `ChatLookTest` fail with `UncaughtExceptionsBeforeTest`. The exception was the known leak from `CallServiceTest` ("an Error from a start's voice lookup is not swallowed"), not this branch's code; `ChatLookTest` alone was green, and the next full run was green.

## Review round 2

The review of 863b0ef (claude-sonnet-5-5) found that an approval could show a command that meant something else than what runs, and touch targets under 48 dp.
- Red first: the new and changed tests on 96ada6c, before the fix, failed 10 of 22, each at its assertion (`round2-red.txt`).
- The fix, at 726f77a:
  - the wrapper is dropped only for exactly `bash -c '…'` or `sh -c '…'` with nothing after it;
  - `~` is used only for the bot's own home, which the app doesn't know yet, so never today;
  - "Show as written" reveals the exact command, and the receipt names it as written;
  - the jump button, answer chips, receipt rows and the work-log header are 48 dp targets.
- Targeted tests (`ui.feed.*`, `FeedScreenTest`, `Conversation*`): 54 tests, 0 failures.
- Full lane at fb0e8b3: 682 app, 161 call and 17 speech tests, with 0 failures and 0 skipped. The app tests ran fresh; `:call` and `:speech` were up to date.

Commit ids above round 2 (b0db89b, c3ac2cc, 5584627, d8b7572 and the like) are from the archived history (T-274): the same content has other ids here.

## Review round 3

The Opus re-check of 08c3f5e found that the command box could hide what runs, low-contrast feed text, invisible characters, a blank command shown as an empty box, and a wrong TalkBack label. Red first: `round3-red.txt` (4b0da7a, then a161727 with native graphics for the width tests). Fix: af1be5f. Targeted after the fix (`ui.feed.*`, `ui.markdown.*`, `FeedScreenTest`, `ConversationScreenshotTest`, `ComposerActionsTest`, `ConversationScreenTest`): 91 tests, 0 failures. The screenshots are refreshed: step counts and times are now in `onSurfaceVariant`.
