# T-222 proof: rich chat

Streaming Markdown, working lines, approval and question cards, voice turns inline, bot faces. The first round ran on bjslab through the job queue, except focused plugin test runs (allowed raw by the handbook). The review fixes (below) ran on Burooj's Mac through `radio-mac-gradle`, which he approved for Gradle builds, and on bjslab for the plugin.

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1a | Store test: tool start and finish become one working line | **Passed**, red first | `ConversationItemsTest › tool start and finish become one working line naming what the tool does`, and `a turn that ends closes a tool line the bot never finished`. Red: `app-red.txt` (the store ignored the events). Green: `app-green.txt`. |
| 1b | Store test: an approval request becomes a card | **Passed**, red first | `an approval request becomes a card offering the bot's choices` (from the plugin's recorded `stream-approval.json`). |
| 1c | Store test: a tap on the card sends the approval through the outbox | **Passed**, red first | `a tap on the card sends the approval through the outbox, once, even across lost signal`; also `a second tap … sends nothing`, `a card that expired before the tap arrived says so…`, `an approval that expires closes its card`. |
| 1d | Store test: a question becomes a card with its choices unanswered | **Passed**, red first | `a question becomes a card with its choices unanswered`. |
| 2a | Screenshot test: a fixture with a heading, a code block and a table, light and dark | **Passed**, red first | `ConversationScreenshotTest › light palette`, `dark palette` (red: the screen showed raw Markdown). PNGs: `conversation-light.png`, `conversation-dark.png`. |
| 2b | Burooj compares the PNGs with the mockup | **Needs Burooj** (`proof: human`) | Compare with `docs/design/2026-12-13-directions/` and `PICK.md`. |
| 2c | Device screenshot | **Not run: no ADB (phone off Wi-Fi)** | `phone-recipe.md`, proof 1. Earlier the phone was in Burooj's hands; today it is handed to agents, but it is on mobile data and wireless debugging needs Wi-Fi. |
| 3a | A real Hermes Agent approval, approved through the card's plugin path, lets the run continue | **Passed** (live, on the final plugin head `4dde619`) | `round3-live.txt`, `round3-live-streams.txt`. Otto, over Radio, ran `mkdir -p /tmp/cockpit-t222 && rm -r /tmp/cockpit-t222`; Hermes Agent held it (`approval.requested`), the POST the card sends answered `once` (200, `approval.resolved` answered), the tool finished and the turn completed with "done". Otto's approvals were manual for that window only (below). It also passed on `d583b97` in round 2 (`round2-criterion3-live.txt`). |
| 3b | The tap's code path, in tests | **Passed**, red first | Plugin: `test_cards.py` builds a real Hermes Agent approval entry, answers it with the same POST the app sends, and checks the gate resolved it `once` (9 passed; red in `plugin-red.txt`). App: `ConversationScreenshotTest › a tap on an approval card answers that card with the choice tapped` → view model → store → outbox → `HermesBackend.answerApproval` (POST `/approvals/{id}`; the outbox path is in 1c). |
| 3c | The tap on the phone | **Not run: no ADB (phone off Wi-Fi)** | `phone-recipe.md`, proof 2. |

Voice turns: `kind` comes through the codec on the stream and on history pages (a missing `kind` is text, for history before T-232), and into the store (`ConversationItemsTest › kind comes through the codec…`, `a voice turn is kept as one…`; red: the codec dropped `kind`). Existing rows survive the schema change (`ConversationStoreTest › a version 1 database gains T-222's columns and keeps every message`).

## Runs

- **Round 3 (routed profiles' tool progress):** plugin 130 passed on `4dde619` (`round3-plugin-full.txt`); app code unchanged since `b6f1143`, whose run stands (251 app, 14 call, 12 speech passed; `assembleDebug` succeeded). Live on `4dde619`: `round3-live.txt` (script: `round3-live.sh`).
- **After merging T-221 (`cd1aed6`):** green on `b6f1143`: 251 app, 14 call, 12 speech tests passed, 0 failed; `assembleDebug` succeeded; plugin 128 passed (`round3-merge-green.txt`). Criterion 3 was rerun live on `4dde619`, after this merge (round 3).
- **Round 2:** app red 5 failed for their stated reasons, the widened link test passed (`round2-app-red.txt`); green on `c0b6651`: 179 app, 14 call, 12 speech tests passed, 0 failed (`round2-app-green.txt`); `assembleDebug` succeeded (`round2-app-assemble.txt`); plugin 92 passed (`round2-plugin-full.txt`). Live criterion 3 on `d583b97` (`round2-criterion3-live.txt`; the script is `round2-criterion3-live.sh`).
- **Plugin (review fixes):** 71 passed on the final plugin code (`review-plugin-full.txt`).
- **App (review fixes):** red 14 of 66 failed, then all 7 hostile parser inputs after resizing (`review-app-red.txt`); green 108 passed (`review-app-green.txt`); `assembleDebug` succeeded (`review-app-assemble.txt`).
- **Plugin:** `test_cards.py` red against main's plugin (`plugin-red.txt`: 7 failed, the 2 auth tests passed because auth runs before routing), then 9 passed, with and without recording fixtures. `test_scripts.py` red then green for the uninstall change (`plugin-scripts-red-green.txt`). Full suite: 67 passed on `f463bdd`, the last commit to touch the plugin (`plugin-full.txt`).
- **App red** (`app-red.txt`): 21 tests, 15 failed, each for its stated reason, against four deliberate breakages. The other 6 are parser tests written after the parser; only the parser's streaming test has a red, and it found a real flicker (a list's next `-` split off as a paragraph), fixed before the PR.
- **App green:** full `testDebugUnitTest`, 87 passed, 0 failed on `a577dcb` (`app-green.txt`); `assembleDebug` succeeded on `04f11e7` (`app-assemble.txt`). App main code is the same in both and in the final commit.
- **Order, honestly:** the red run was queued first but failed to compile twice (a non-exhaustive `when` in the stub, then a type error in a breakage), so the first full green run (`04f11e7`) ran before the real red. That first green run had 4 failures, all in tests: the screenshot test matched the reply's table cell "eu-west" as well as the question's toggle, and T-210's schema test still expected version 1. Both fixed in `11fdf73` (the schema test now expects 2, with a new migration test beside it); the final green run came after the real red.

## Review fixes (PR #11)

Two reviews of `ed16be3`: Hydrogen (gemini-4-hydrogen, 8 findings) and Sonnet (9). Red first where it is code: `review-app-red.txt` (app, Mac), `review-plugin-red-green.txt` (plugin). Green: `review-app-green.txt`, `review-app-assemble.txt`, `review-plugin-full.txt`.

| Finding | Result | Where, and the test |
|---|---|---|
| Hydrogen 1 (blocker), Sonnet 6: quadratic and worse Markdown parsing, on the UI thread | **Fixed** | `MarkdownParser.kt` reads lines without backtracking regexes, looks up link and emphasis partners in arrays built once, closes code spans on an exact run, and builds text in builders. `Markdown.kt` parses text over 4,000 characters on `LocalMarkdownDispatcher` (default `Dispatchers.Default`), showing the previous blocks (or before the first parse, the plain text) meanwhile. Tests: seven hostile inputs in `MarkdownParserTest`, each bounded at 2 s (old parser: all seven timed out; new: at most 0.23 s), and `ConversationReviewTest › a long reply is parsed off the main thread…`. |
| Hydrogen 2: every block recomposes on each delta | **Fixed** | `@Immutable` on `Block` and `Span`, so equal blocks skip. Not measured by a test. |
| Hydrogen 3, Sonnet 7: links not tappable, target invisible, no scheme filter | **Fixed** | `LinkAnnotation.Url` for `http`, `https` and `mailto` only; anything else stays plain text. The target's host follows the link text, as ` (example.com)`. Test: `ConversationReviewTest › a link can be opened, shows where it goes…`. |
| Hydrogen 4: two carets after a quote | **Fixed** | Test: `› a streaming reply that ends in a quote shows one caret`. |
| Hydrogen 5: `BotFace` ink colours outside `Theme.kt` | **Disputed** | The ink is picked by the luminance of the bot's own colour, for contrast on that colour; it doesn't belong to either palette. Sonnet read it the same way. To reverse: add two ink roles to `RadioColors`. |
| Hydrogen 6, Sonnet 5: streaming pulls Burooj back down; a tall reply's tail isn't followed | **Fixed** | The list follows only while at the end: a drag, or any scroll that ends short of the end, stops it until Burooj returns. It follows to the bottom edge of the last item. Tests: `› a reply that grows doesn't pull Burooj back down…` and `› at the end, a reply that grows stays in view`. |
| Hydrogen 7: an answer given elsewhere claims Burooj's unsent tap | **Fixed** | `resolveCard` keeps Burooj's answer only if the run took it. Test: `ConversationItemsTest › a card answered elsewhere while a tap is on its way doesn't claim the tap`. |
| Hydrogen 8, Sonnet 9: coverage gaps | **Fixed** | Cross-bot card rule (plugin and app), a second migration run, a question's answer through the outbox and a second tap on it. These passed at once: they pin behaviour that was already right. |
| Sonnet 1: tool-progress messages off only in the default profile | **Fixed**, red first, and checked live | Round 2 found it still failing live: Hermes Agent's `platform_registry.get()` looks only in the current profile's scope, so a turn routed to a bot's profile never saw the plugin's `display_overrides`. `install.sh` now runs `plugin/profile-display.sh`, which writes `display.platforms.cockpit.tool_progress: off` into each profile a cockpit route reaches, through `hermes -p <profile> config set`; `uninstall.sh` removes it. Tests: `test_scripts.py › test_install_turns_radio_tool_progress_off_in_each_routed_profile_only`, `› test_uninstall_turns_radio_tool_progress_back_on…` (red: `round3-profile-display-red.txt`). Live on `4dde619`: one `tool.started` per tool and no tool-progress message, in both turns (`round3-live-streams.txt`). |
| Sonnet 2: a refused tap is shown as expired | **Fixed** | Plugin: a tap the gate refuses returns 403 `not_permitted` and leaves the card open. App: `BackendException.NotPermitted`, card state `Refused`, worded "Radio isn't allowed to answer this one… Hermes Agent is still waiting: answer it where it was asked." Not retried. Tests: `test_a_tap_the_gate_refuses_leaves_the_card_open_and_says_so`, `ConversationItemsTest › a tap Hermes Agent refuses says so…`, `ConversationReviewTest › a refused tap says…`. |
| Sonnet 3: Always Allow is one tap | **Fixed** | A second step: "Always allow? Hermes Agent will stop asking before commands like this one, from now on." with Yes, always allow / Cancel. Test: `› always allow asks once more before it answers`. Whether to offer it on the phone at all stays Burooj's call. |
| Sonnet 4: multi-select questions submit on the first tap | **Fixed** | Plugin takes `{"answers": [...]}` and hands Hermes Agent's clarify tool a JSON array. The app keeps `multi_select`, lets taps choose, and sends with "Send answers", in the order offered. Tests: plugin `test_a_multi_select_question_takes_several_choices_in_one_answer` (records `stream-question-multi.json`), `ConversationItemsTest › a multi-select question takes several choices…`, `ConversationReviewTest › a multi-select question…`. |
| Sonnet 8: cards only in memory | **Deferred** (`shortcut:`) | The marker in `plugin/cockpit/adapter.py` now names both upgrade triggers: history scroll-back (T-229) and a push notification announcing a card (T-221). |

### Round 2 (after both re-checks)

Hydrogen's and Sonnet's re-checks of `e92f698` both said ready to land, with these findings. Red on `e92f698` with only the tests changed (`round2-app-red.txt`); green on the merge commit `c0b6651` (`round2-app-green.txt`, `round2-app-assemble.txt`, `round2-plugin-full.txt`). Main (`c472582`) was merged in, not rebased, so the reviewed heads stay ancestors.

| Finding | Result | Where, and the test |
|---|---|---|
| Hydrogen 2: raw text flashes when a stream crosses the in-place parse limit | **Fixed**, red first | `Markdown.kt` keeps the last in-place parse, so the old blocks stay until the off-thread parse lands. Test: `ConversationReviewTest › a reply growing past the in-place limit keeps its blocks while the long parse runs`. |
| Hydrogen 3, Sonnet 5: a refused card that later closes reads "Too late" | **Fixed**, red first | A refused answer never left the phone, so closing the card (expiry, or a backend restart) drops it: "Closed without an answer". Tests: `ConversationItemsTest › a refused card that later expires…`, `› a refused card that a backend restart closes…`. |
| Sonnet 1: list markers still backtrack (100k spaces then U+0085: 28.8 s) | **Fixed**, red first | List markers, the streaming bare marker and quote lines are scanned by hand; no regular expression is left in `ui/markdown/`, so the KDoc's claim holds. Test: `MarkdownParserTest › list markers padded with spaces before a stray line separator` (bullet and ordered, U+0085 and U+2028): timed out at 2 s before, 0.03 s after. |
| Sonnet 2: sending a message while scrolled up leaves it out of sight | **Fixed**, red first | A new last message that is Burooj's own brings the list back to the end. Test: `ConversationReviewTest › sending a message while scrolled up goes back to the end`. On a real device: waits for ADB (Sonnet 3). |
| Sonnet 6: link schemes; the contract's 403 row out of order | **Done** | The link test also covers `mailto`, plain `http` and `HTTP://` (passed at once: `openableLink` already lowercases the scheme). The 403 row now precedes the 404s in `docs/contract/v0.md`. |
| Sonnet 4: persist cards first | **Skipped** (orchestrator adds it to T-221) | |
| Merge with main | **Done** | `drainAnswers` runs inside T-228's lease after the messages; a card tap is stored and scheduled under `NonCancellable`, like T-238's send. A failed message shows T-238's reason in T-222's sentence-case wording; T-238's screen test now expects "Not sent: …" (capitalised), the one change to a test from main. |

Not acted on, from Sonnet's design notes: the approval text is Hermes Agent's own ("Hermes wants to run…") under an "APPROVAL · OTTO" header; a wide table squeezes its columns; the card's structured `command` isn't shown on its own. Each is small and visible in the PNGs; for Burooj's comparison.

## Decisions (provisional; each recorded on T-222)

- **Markdown: our own small parser and renderer**, not a library (`ui/markdown/`). A reply is re-parsed on every delta, so the parser is linear in the text, and text over 4,000 characters is parsed off the main thread. The rules are chosen so streaming text never flickers (an open fence is already code, a table shows from its header row, an unclosed `**` is bold to the end, blocks above the last never change). It covers what bots write in chat; anything else shows as text. No third-party code, so no new license. To reverse: swap `Markdown()` for a library renderer; the parser test fixture shows what it must handle while streaming.
- **Bot faces:** the contract's `face_url` is always null today, so a face is the bot's initial on its colour, in Material 3 Expressive's 9-sided cookie shape (`ui/BotFace.kt`). To reverse: load `face_url` when bots get faces (T-206 lists faces as later work).
- **Tool lines come from Hermes Agent's live status** (`set_status_text`), not plugin hooks (scoped per profile; the cockpit plugin loads in the default one). The label is Hermes Agent's phrase ("is running …"), shown after the bot's name. `install.sh` turns the gateway's tool-progress messages off for the cockpit platform only. To reverse: per-profile hooks, and restore `tool_progress`.
- **Voice turns show a mic badge, not a play control**, because no audio is kept (`shortcut:` in `ConversationScreen.kt`).
- **Cards are held in the gateway's memory** and the stream's replay buffer, not in history (`shortcut:` in `plugin/cockpit/adapter.py`).
- **Always Allow asks twice** on the phone (a confirmation, not a hidden choice). To reverse: drop `AlwaysAllowConfirmation` in `ConversationScreen.kt`, or filter `always` out of the card's choices to hide it.
- **A refused tap is not retried**: Hermes Agent refuses by who is answering, so a retry would be refused the same way. To reverse: treat `NotPermitted` as retryable in `Outbox.drainAnswers`.
- **Theme:** Studio Lavender (light) and Night Cockpit (dark) as Material 3 colour roles in `ui/Theme.kt` only, following the system's dark mode, with `MaterialExpressiveTheme` and `MotionScheme.expressive()`; Material 3's type scale. From Expressive Pulse: the voice bubble and the dark code panel. Expressive parts used: `LoadingIndicator`, `ButtonDefaults.shapes()`, `OutlinedToggleButton`, `MaterialShapes.Cookie9Sided`.

## Known weaknesses

- A finished tool line keeps Hermes Agent's present-tense phrase ("Otto is reading deploy.log…"), only greyed with a dot instead of the loading shape. The contract sends no past-tense label.
- The screenshot is a tall Robolectric window (400 × 1900 dp), so the list ends well above the composer; on a phone the list scrolls.
- The loading shape is a single frozen frame in the PNGs (the clock is stepped by hand).
- Re-parsing on every delta is still work in proportion to the whole reply each time, so a reply's total parsing grows with the square of its length over a stream. It is off the main thread beyond 4,000 characters and linear per parse, which the reviews asked for; parsing only the changed last block would remove the square.
- A long reply's first frame (opening a conversation with one) shows its raw text until its parse lands, usually within a frame.

## What the live proofs did on bjslab

Round 3, on the final plugin head (`round3-live.txt`):

- 19:30:41Z: `INSTALLED_FROM` was `cd1aed6` (main, deployed). The 8 routed profiles' configs were backed up. Otto's approvals went from `smart` to `manual` at 19:30:45Z (this also applied to Otto on Telegram).
- Branch plugin `4dde619` installed: it wrote `display.platforms.cockpit.tool_progress: false` into the root config and the 8 routed profiles, and nothing else. Otto's Telegram and Discord display lines were unchanged. The gateway restarted idle.
- One approval proof and one tool-using turn (19:34Z).
- 19:34:25Z: Otto's config restored from its backup (byte-identical; mode `smart` again, guardian consulted). The cockpit display key was removed from the other 7 profiles. Otto, Rose, Klaw and Burooj Inc. are byte-identical to their backups. Accountant, Coach, Cook and Librarian are equal as YAML and keep their comments; `hermes config` rewrote their formatting. Then the backups were deleted, so that formatting difference wasn't captured (shortcut: delete on YAML equality; keep them next time).
- Main's deployed plugin `cd1aed6`, from a clean checkout, was reinstalled, and the root's `display.platforms.cockpit` was unset. The gateway restarted idle. `INSTALLED_FROM` = `cd1aed6`. The ntfy settings are the same before and after (`ntfy_base_url`, `ntfy_token_secret_id`). Main's `access-check.sh`: 401 without a key, 200 with a throwaway key, 401 once it is revoked, and listening on the tailnet address only. The key file was deleted. `history.db` was untouched.
- Otto's manual window: 19:30:45Z to 19:34:25Z on file. The gateway reloaded the restored config at its restart, a minute or two later.

Round 2 (on `d583b97`; `round2-criterion3-live.txt`): the same proof, which first showed the doubled tool lines. Otto was on manual from 19:11:30Z, at most until 19:16:31Z. Main's `c472582` was restored then.

## Needs Burooj

1. Compare `conversation-light.png` and `conversation-dark.png` with the mockup.
2. The phone recipe, when convenient: the device screenshot, the tap on the phone, and scroll-follow on a real device.
3. Revisit, if wanted: the orchestrator chose writing the cockpit display key into the routed profiles (option (a)) under the standing order.

## Rerunning

- App: `~/.local/bin/radio-mac-gradle <worktree> :app:testDebugUnitTest`, then `… :app:assembleDebug` as its own run (Mac). On bjslab: `cockpit resources run --profile local-small -- app/build.sh :app:testDebugUnitTest`. The screenshot test writes its PNGs to `app/app/build/screenshots/T-222/`; the committed ones were rendered on the Mac from the final code (they differ from bjslab's renders only in anti-aliasing).
- Plugin: `cockpit resources run --profile local-small -- plugin/test.sh`.
