# Evening design review, 14 Dec 2026 (main 6f589e0)

A read-only review of Radio's UI against Material 3 Expressive and the T-269 direction ("Radio's chat matches T3 Code's mobile chat"). It is meant for a worker to fix tonight's quick wins. Nothing here is committed.

**How it was checked**
- All six Compose screenshot tests ran green on the Mac lane at 6f589e0: Shell, Conversation, ComposerActions, BotChat, Face and CallNotification. I looked at every PNG, in light and dark.
- I added stress renders the suite lacks: 1.3× font, a 52-character bot name, 13 bots of which 7 have Bot Chat, 128 unread, and a 400-line reply.
  - They ran from a scratch copy of the repo, so the worktree has no code change.
  - The data is synthetic. The PNGs and the test source are in `docs/design/2026-12-14-evening-review/` (untracked).
- I read the Compose code for touch targets, motion, states, insets, TalkBack and contrast. Contrast figures are WCAG ratios that I computed from `Theme.kt`.
- **Not checked:**
  - the phone itself: no adb, so no real keyboard, real TalkBack or real "Remove animations";
  - the Feel page, the call screen, the setup screen and the update banner, which have no screenshot tests. I read their code only;
  - Mobbin comparisons. I skipped them because the T-269 references (T3 Code and Threebot) already set the bar.

**Call/voice marker.** Items marked **⚠ CALL/VOICE** touch `CallScreen`, `FeelScreen`, voice or call code. Another PR is changing CallService, CallEngine, wake and the Feel page right now, so coordinate before taking those items.

---

## Top 5 quick wins (S, UI-only, tonight)

### 1. A "Bot Chat" button on a row crushes the row's name and last line
- **Where:** `BotListScreen.kt:332-339`, where the `TextButton("Bot Chat")` sits in the row's trailing slot. Renders: `evening-review/list-1x-light.png` and `list-1.3x-dark.png`.
- **What's wrong:** every bot with a Bot Chat loses about 120 dp of text width.
  - At 1×, Klaw's line reads "Needs appr…" and Otto's reads "Two meetings tod…".
  - At 1.3×, **Otto's name collapses to "…"**: the Default tag and the time take all the width left. The long-named bot reads "The Ex…", and Klaw's line reads "Nee…".
  - The committed proofs never showed this, because no fixture bot had `botChat = true`.
- **Why it matters:** the home list is the first screen Burooj sees. With real bots that have a Bot Chat, it looks broken, and the bots' last lines, the reason to scan the list, are gone.
- **Fix:** move the button off the trailing edge. Make it a small tonal chip (`AssistChip` or a compact `FilledTonalButton`) on its own line under the last line, or a third line in the text column. Keep the label and the TalkBack name "Bot Chat with X". This is a placement change; the label's length stays Burooj's call.
- **Size:** S (about 15 lines). UI-only.

### 2. The `outline` colour role is at 1.3–1.5:1, so off switches and field borders nearly vanish
- **Where:** `Theme.kt:75` (light, `0x241B1830`) and `Theme.kt:114` (dark, `0x29F5F3FF`). Their contrast on the page is **1.34:1** in light and **1.47:1** in dark. Material 3 uses `outline` for component boundaries, which need 3:1 (WCAG 1.4.11).
- **What's wrong:** M3 draws these with `outline`:
  - an unchecked `Switch`'s border and thumb, as in "Spoken cues" on the Feel page (**off by default**) and "Quiet" on the setup screen;
  - an `OutlinedTextField`'s border, as in Bot Chat's input and the setup screen;
  - the work log's chevron and done tick (`feed/FeedRows.kt:193, 243`), the receipt's dash (`feed/Cards.kt:94`), and, as the renders suggest, Deny's outlined border (`wave2-a/light.png`, `dark.png`).
- **Why it matters:** an off switch that can't be seen reads as no switch at all. The fold chevron, the only sign that a work row opens, is barely visible in either theme.
- **Fix:**
  - Make `outline` opaque. Proposed: light `#8A85A3` (3.33:1 on the page, 3.12:1 on `surfaceContainer`) and dark `#6F6A88` (3.92:1 on the page, 3.35:1 on `surfaceContainerHigh`).
  - Move the Markdown hairlines, which want to stay quiet, to `outlineVariant`: code-block and table borders, rules and the quote bar (`markdown/Markdown.kt:178, 189, 213, 307, 311`).
- **Size:** S (about 8 lines). UI-only. It changes how the Feel page's switch looks through the theme, but no Feel code.

### 3. The composer doesn't capitalise the start of a sentence
- **Where:** `Composer.kt:136-149`. The `TextField` has no `keyboardOptions`, and there are none anywhere in `ui/`. Bot Chat's `OutlinedTextField` (`BotChatScreen.kt:245`) has the same gap.
- **What's wrong:** Compose's default asks the keyboard for no capitals, so Gboard starts every message lowercase.
- **Why it matters:** it affects every message Burooj types, and it is a small sign that the app wasn't finished.
- **Fix:** `keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)` on both fields.
- **Size:** S (4 lines). UI-only.
- **Verify** on the phone with Gboard. The emulator's keyboard doesn't show this.

### 4. Bot Chat's chrome doesn't match the rest of the app
- **Where:** `BotChatScreen.kt:116`, `:192`, and the whole screen (render: `T-268/bot-chat-dark.png`).
- **What's wrong:**
  - The navigation icon is the word "Back" in a text button. Every other screen uses the arrow.
  - The screen isn't wrapped in `BotTheme(bot)`, so its accents are app-lavender, not the bot's colour.
  - The bot's own bubbles use `onSurfaceVariant` text, so the bot's own words are dimmer than another bot's (`tertiaryContainer`) and than Burooj's.
- **Why it matters:** Burooj moves between the conversation and Bot Chat with the same bot. Today they look like two apps.
- **Fix:**
  - Use `IconButton(onClick = onBack) { Icon(ic_arrow_back, "Back") }`.
  - Wrap `BotChatContent` in `BotTheme(bot)`.
  - Give `THIS_BOT` `onSurface` text on `surfaceContainerHigh`.
  - The deeper rework is item B.
- **Size:** S (about 8 lines). UI-only.

### 5. "Select text" shows raw Markdown, and the sheet's preview keeps the list dashes
- **Where:** `MessageActions.kt:204` draws `Text(message.text)` inside the `SelectionContainer`. `MessageActions.kt:258`, `preview()`, strips `* _ \`` but not the list markers or `#`. Render: `wave2-b/actions-sheet/dark.png` shows "Two things: - 2:30 call… - 4:00 dentist".
- **What's wrong:** selecting text from a bot's reply shows `**2:30**` and the other Markdown source.
- **Why it matters:** "Select text" exists to grab a phrase from a reply. Asterisks in the selection make it a chore.
- **Fix:**
  - For bot messages, draw `Markdown(message.text)` inside the `SelectionContainer`. Keep raw text for Burooj's own messages.
  - In `preview()`, also drop `^\s*([-*+]|\d+\.|#{1,6})\s+` at line starts before joining.
  - Copy can stay as Markdown, since pasting into notes wants it; say so in a code comment.
- **Size:** S (about 6 lines). UI-only.
- **Verify** that a table or code block selects cleanly inside the `SelectionContainer`.

---

## Other S items, worth taking if time allows

6. **The failed-state title truncates even at 1×.**
   - **Where:** `BotPresence.kt:37`. "The last turn didn't finish" shows as "The last turn didn't fin…" in the top bar (`wave2-b/failed-turn-retry/dark.png`).
   - **Fix:** use "Last turn failed" as the label, and keep the long form for TalkBack if wanted.
   - **Size:** S (1–3 lines). UI-only.
7. **The approval card's amber breaks "one meaning per colour".**
   - **Where:** `feed/Cards.kt:136` uses `directMode` (amber) for the "APPROVAL NEEDED" kicker, and `:94` ticks receipts in `gateOpen` green. PICK.md reserves amber for direct mode and green for gate open, because the call screen uses them as states.
   - **Fix:** use the bot's `primary` (as the open card's border already does) or `tertiary` for the kicker, and `onSurfaceVariant` for the receipt tick.
   - **Size:** S. UI-only.
8. **A bot's description reads like a message on the list.**
   - **Where:** `BotListScreen.kt:345-349`. Ledger with nothing said shows "Money" as its last line, styled like a real line (`wave2-c/light.png`).
   - **Fix:** draw the fallback in italic `onSurfaceVariant`, or as "No messages yet · Money".
   - **Size:** S. UI-only.
9. **Retry is the loudest action even when it can't work.**
   - **Where:** `MessageActions.kt:313-320`. Retry is in `error` red, while Edit and Discard are in primary. For a refusal like "That file is over 20 MB" (`wave2-b/composer-and-failures/light.png`), Retry fails the same way again.
   - **Fix:** draw Retry in the same quiet colour as Edit and Discard. Later, hide it for refusals the phone itself made: that needs a "permanent" flag on the problem, which makes it M.
   - **Size:** S for the colour. UI-only.
10. **Nothing announces itself to TalkBack.**
    - **Where:** no `liveRegion` anywhere in `ui/`. A changed status line ("Working…" to "Waiting for you"), a new activity row or the offline pill is silent.
    - **Fix:** add `semantics { liveRegion = LiveRegionMode.Polite }` on the top bar's status `Text` (`ConversationTopBar.kt:103`), `ActivityRow` and `OfflineNotice`.
    - **Size:** S (3 lines). UI-only.
    - This matters less for Burooj than the rest, unless he drives by voice and screen reader.

---

## The rest, ranked (M and L)

### A. The call screen was never designed. L, ⚠ CALL/VOICE
- **Where:** `CallScreen.kt` as a whole.
- **What's wrong:**
  - **Colours and face:** `StateColors` says "Placeholder tones until the design is built (T-222)" (`CallScreen.kt:234`). The face is static (`BotFace(bot, 112, decorative = true)` with no presence), and the screen isn't in `BotTheme`.
  - **Missing from PICK.md:** the live-mode picture (Hermes's face large, the bot's face small) and the "Hermes · relaying Otto" label are absent.
  - **Transcript and buttons:** the transcript is a plain `LazyColumn` that always jumps to the end, even while Burooj reads back. The talk button is a 120 dp `FilledTonalButton`, where Material 3 Expressive offers a much richer shape.
  - **No screenshot test,** so nobody has looked at this screen in review.
- **Why it matters:** calls are the reason Radio exists. After tonight's polished chat, the call screen will feel like the old app.
- **Fix:** design pass tied to T-222's call criteria.
  - Use the presence face (Speaking, Waiting and Listening map onto `BotPresence`), `BotTheme` and the Expressive shapes.
  - Keep PICK.md's driving-safety rules: End call full-width at the bottom, labels as actions only.
  - Add a `CallScreenScreenshotTest` first.

### B. Bot Chat is a second, older chat UI. M–L, UI-only
- **Where:** `BotChatScreen.kt`.
- **What's wrong:**
  - **Separate components:** its own composer (`OutlinedTextField` and a "Send" text button, `:242-258`), card-like bubbles for bots, and a "🤖" emoji for other bots instead of their faces (`:201`).
  - **Scroll:** it jumps to the end on every new line even while Burooj is reading back (`:154`). There is no jump-to-latest.
  - **Actions and Markdown:** no long-press actions, and no Markdown for Burooj's own lines.
- **Why it matters:** Bot Chat is where Burooj watches his bots coordinate. It is the screen that most needs faces, to tell who is speaking.
- **Fix:**
  - Rebuild it on the conversation's parts: `Composer`, `BotReply`, `MyBubble` and `HoldForActions`.
  - Put each other bot's `BotFace` (24 dp) beside its name.
  - Reuse `Messages`' follow-only-at-the-end logic.

### C. The home screen has no thumb-reach action and no search. M, touches only the call entry
- **What's wrong:** PICK.md chose "search and 'Call Otto' at thumb height at the bottom". The home screen has neither: every action is in the top bar, out of a one-handed thumb's reach.
- **Why it matters:** with 9 or more bots (`list-1x-light.png`), the only way to find one is scrolling, and starting the most common action, a call to Otto, takes two taps at the far end of the screen.
- **Fix:**
  - Add an M3 Expressive `ExtendedFloatingActionButton` "Call Otto", which collapses on scroll. It calls the existing `onCall(defaultBot)` navigation and touches no CallService code.
  - Add a search field later.

### D. The Feel page is a plain settings list, not the Expressive page PICK.md drew. M, ⚠ CALL/VOICE (Feel page)
- **Where:** `FeelScreen.kt:120-140`.
- **What's wrong:**
  - The choices are `RadioButton` rows with 4 dp padding, so each target is about 32 dp tall. That is under 48 dp, though the full row width is tappable.
  - There are dividers between every switch, where PICK.md called for "connected button groups and timing chips".
  - There is no screenshot test.
- **Fix:**
  - Make each choice an M3 Expressive connected `ButtonGroup` (`ToggleButton`s).
  - Put each section in a `surfaceContainer` card like the home list's segments.
  - Raise each row to `heightIn(min = 48.dp)`.
  - Take this after the other PR on the Feel page lands.

### E. In 3 of 7 presences, the bot's face turns into a glyph. Taste, for Burooj
- **Where:** render `wave2-c/faces-light.png`.
- **What's wrong:** Thinking turns the face into three dots, Working into a slanted bar and Failed into "!" (Threebot's states). In the 40 dp top bar, for most of an active turn, the bot's identity is gone. On failure, the "!" replaces the face for a few seconds (`BotPresence.kt:470`).
- **Fix (if wanted):** keep the character visible and add the state as an overlay or a small badge. This is new information, not a re-opening of the rose shape.

### F. Screenshot coverage is missing for five surfaces. M
- **What's missing:** Feel, the call screen, setup, the update banner and the share picker. No 1.3× font or long-name fixtures exist either; this review's stress test is a ready start (`evening-review/ReviewStressScreenshotTest.kt.txt`).
- **Why it matters:** items 1 and A would have been caught in review.

### G. The notifications bell is ambiguous. S–M, UI-only
- **What's wrong:** the bell (`BotListScreen.kt:152`) always opens setup, even after setup is done, and duplicates the setup card. Its TalkBack name is "Notifications", but it doesn't show notifications.
- **Fix:** hide it once setup is complete, or move it into the ⋮ menu as "Notifications and battery".

### H. The dictation waveform is random, not the microphone's level. ⚠ CALL/VOICE
- **Where:** `Composer.kt:289-311`, already marked `shortcut:`.
- **Fix:** feed the real level once VoiceFront exposes it. Not for tonight.

### I. Reduced motion is unverified
- **What's known:** only `BotFace` checks `ANIMATOR_DURATION_SCALE` (`BotFace.kt:70`). Compose scales its own animations by the system animator scale, so finite animations should snap and the shimmer sweeps should stop.
- **What to do:** turn on "Remove animations" on the phone and look at the work-log shimmer (`FeedRows.kt:116`), the activity row and the voice halo (`VoiceMessageUi.kt:274`). Nothing to fix unless that shows a problem.

### J. Notes that aren't findings
- The call notification render (`T-273/ongoing-expanded.png`) shows "−499244:44:36" and a blank red End button. That comes from Robolectric's renderer (`when = 0`, no button text); I judged nothing from it. ⚠ CALL/VOICE.
- In the current `failed-turn-retry` render, the Call button is hot pink. The fixture's Otto has no colour, so the id hash picks magenta. It is not a bug, but bots with no backend colour get an arbitrary one; consider setting colours on the bots' profiles.

---

## What is already good (particulars)

- **The home list is genuinely Expressive:**
  - It is a segmented group with 24/6 dp corners and 2 dp gaps (`BotListScreen.kt:245`), under a `LargeFlexibleTopAppBar`.
  - Its subtitle says the state of everything in one line ("Klaw needs you", "3 new replies").
  - Each bot's accent is toned until it reads at 4.5:1 on every surface (`Theme.kt:273`).
  - The unread badge caps at 99+.
  - Each row is one TalkBack stop, with a composed name ("Klaw, needs you").
- **The conversation reads like T3 Code:**
  - full-width replies, Burooj's messages in a quiet neutral bubble, DM Sans, and a theme-aware code block and table;
  - a turn rhythm (18, 7 and 4 dp gaps) instead of a flat gap.
- **The work log and its cards are the strongest part:**
  - Tools fold into "Worked for 2m 43s · 2 steps", with a live timer and T3's shimmer while running.
  - Settled cards shrink to receipts that a tap reopens.
  - "Always allow" takes a deliberate second tap.
  - The command shows without its shell wrapper, with "Show as written" one tap away and invisible characters shown as codes. That is safety work done well.
- **Scrolling is careful:**
  - The list follows the end only while Burooj is at the end.
  - The keyboard lifts the list only when he is at the end.
  - His own new message pins under the top bar while the reply grows.
  - Only rows that arrive while the screen is open fade in; history and older pages don't.
  - "Loading earlier messages…" floats over the list instead of pushing it.
  - The 400-line reply opens settled at its end (`long-reply-dark.png`).
- **States are designed, not blank:** empty ("Say hello to Rose" with the bot's own description), catching up, offline (an inverse-surface pill, held so it doesn't blink) and failed ("Can't reach your bots / bjslab didn't answer in 10 s / Try again").
- **Touch targets were fixed in review:** the work-log row, receipts, answer chips, the jump button (48 dp around 44) and the top-bar face are all 48 dp.
- **Motion is consistent:** `MotionScheme.expressive()` drives the springs. The status line cross-fades, the + turns into an ×, and the composer's button scales between Mic and Send.
- **The faces:**
  - The picker reads clearly in both themes, with distinct silhouettes in three named groups.
  - Name matching gives sensible defaults (Cook gets the chef's hat, Ledger the coins).
- **Long names and big text hold up in the conversation:** at 1.3× with a 52-character name, the top bar, composer placeholder and approval card all ellipsize or wrap cleanly (`conversation-1.3x-light.png`). Only the home row breaks (item 1).
