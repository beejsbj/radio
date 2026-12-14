# T-290: Bot Chat rebuilt on the conversation's parts

Red: `red.txt` (17 of 23 fail at main 9a2fd22 plus the failing tests, `90d33e87`). Green: 182 of 182 pass in the targeted lane
(`BotChat*`, `SentenceCapsTest`, `Conversation*`, `ComposerActions*`, `MessageActions*`), which includes every conversation screenshot test, so
the conversation's committed PNGs are unchanged. Pictures: `before/` and `after/` (synthetic data, the plugin's fixture plus one Markdown reply).

| Criterion | Proof (`BotChatRebuildTest` unless noted) |
|---|---|
| 1 The conversation's Composer, BotReply, MyBubble, HoldForActions | `criterion 1 - ...` (source grep, composer, send, held lines, full width, neutral bubble light and dark); `BotChatScreenTest` |
| 2 Each other bot's 24 dp face beside its name | `criterion 2 - ...` (tags `speaker-face-<id>`, size, left of the name, no "🤖") |
| 3 Follow only at the end, jump to latest | `criterion 3 - ...` |
| 4 Long-press actions and Markdown | `criterion 4 - ...` (sheet on both sides, rendered Markdown, Select text without `**`, preview without dashes) |

Bot Chat's Retry stays; Edit and Discard are hidden for a Bot Chat send, because nothing sits behind them yet (`UnsentNote` with a null `onDiscard`).

## Round 2 (review B1)

A header (face and name) on every change of speaker, this bot included, so a line is never read as the words of the bot above it; consecutive
lines from one bot share one header; Burooj's lines carry none. Each bot's name is in its own accent (BotTheme's toned colour, the one its face
uses). Red: `red-round2.txt` (8 of 30 Bot Chat tests fail at `9210ae65` plus the new tests). Green: the whole `dev.burooj.cockpitradio.ui` package,
280 of 280, which includes every conversation screenshot test. Pictures: `after/bot-chat-turns-light.png` and `-dark.png` (Otto after the Librarian
and after Klaw; Klaw twice in a row), and `after/bot-chat-light.png` and `-dark.png` redrawn. T-268's own pictures are back as main has them.
