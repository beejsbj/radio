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
