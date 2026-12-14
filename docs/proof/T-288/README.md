# T-288: evening design quick wins

From the Opus design review of main 6f589e0 (`docs/design/2026-12-14-evening-review.md`). UI only; no call, voice, wake, cue or Feel code. Synthetic bots and data only (T-274).

Each criterion's test was written first and run red at the code it fixes (`red-N-*.txt` holds the failing message), then green after the fix.

| # | Proof (test) | Red at main |
|---|---|---|
| 1 | `BotListStressScreenshotTest` (1× and 1.3×, light and dark: `before/`, `after/`) | Otto's name shows 0 of 4 characters at 1.3×; the 52-character name 11 of 52 at 1× |
| 2 | `ThemeTest` `outline reads at 3 to 1 …` | outline on the page: 1.34:1 (light) |
| 3 | `SentenceCapsTest` (the focused field's `EditorInfo`) | `inputType` 0x28001, no cap-sentences flag |
| 4 | `BotChatScreenTest` `back is the arrow icon named Back …`, plus `docs/proof/T-268/bot-chat-*.png` | a text node "Back" |
| 5 | `ComposerActionsTest` `Select text …`, `… table and a code block …`, `the action sheet's preview …` | `**` inside the selection; "Two things: - 2:30 call - 4:00 dentist" |
| 6 | `BotPresenceTest` `a failed turn says it in a few words …` | label was "The last turn didn't finish" |
| 7 | `ApprovalColoursTest` | kicker was direct mode's amber, tick gate-open green |
| 8 | `BotListLastLineTest` | description not italic |
| 9 | `ComposerActionsTest` `Retry is drawn in the same quiet colour …` | Retry was the error red |
| 10 | `LiveRegionTest` (status line, activity row, offline pill) | no live region on any |
| 11 | `BotListMenuTest` | a "Notifications" bell in the top bar |

Regenerated PNGs: `docs/proof/T-268/` (Bot Chat), `docs/proof/T-269/wave2-a`, `wave2-b`, `wave2-c` (home, offline, failed). The wave2-a/b images were already out of date against main (the face redraw and the fixture's bot colour), so their diff is larger than this change.
