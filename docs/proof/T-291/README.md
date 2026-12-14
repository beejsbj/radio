# T-291: a thumb-reach "Call Otto" button and bot search on home

From item C of `docs/design/2026-12-14-evening-review.md`, as `docs/design/2026-12-13-directions/PICK.md` drew it ("search and 'Call Otto' at thumb height at the bottom"). UI only: the button uses the call entry the conversation already uses (`CallService.start`, one line in `MainActivity`); no CallService, CallEngine, CallScreen, FeelScreen, wake, cue or voice code changed. Synthetic bots and data only (T-274).

Tests were written first and run red (`red-call-search.txt`: 9 of 12 failed against main plus an unused `onCall` parameter, each on a missing node), then green.

| # | Proof | Red at main |
|---|---|---|
| 1 | `BotListCallSearchTest`: name, 48 dp or more and TalkBack name; calls the default bot, not the first row; collapses on scroll to the icon (still named, still 48 dp, still calls) and opens on the way back; none without a default bot or while loading; never covers the last row or the setup card | no "Call Otto" node |
| 1 | `ShellScreenshotTest`: the button is on the home; its tap calls `otto` | no button |
| 2 | `BotListCallSearchTest`: no search icon at 8 bots, one at 9; typing "KL" leaves only Klaw, closing the search brings every bot back, and the list is back at the top; "zzz" says `No bot named “zzz”`; the call button steps aside while searching | no "Search bots" node |
| 2 | `BotListCallSearchTest` `a scrolled list stays where it was when the activity is recreated …` (`StateRestorationTester`; round 2) | after rotation, a theme switch or a font change the scrolled list went to the top: "Nora's row is not displayed" (`red-round2-restoration.txt`) |
| 3 | `BotListMenuTest` (T-288): no bell, setup is a line in the ⋮ menu | already done in #21 |

A mutation, to see the padding test bite: the list's bottom padding 96 dp → 24 dp fails `the call button never covers the last bot row` ("the last row ends at 836.0.dp, the button starts at 788.0.dp").

T-269's `wave2-c` pictures are that ticket's history and are left as main has them; this change's renders of the same screens are `after/shell-*` and `after/shell-offline-*`.

`before/` is main (`shell-*` is the 6-bot home, `stress-*` the 12-bot list at 1× and 1.3×); `after/` is this change. `after/home-top-*`, `home-scrolled-*` and `search-co-*` come from `HomeCallSearchScreenshotTest`.
