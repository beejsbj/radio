# T-289: the call screen design pass

From item A of `docs/design/2026-12-14-evening-review.md`, in the layout `docs/design/2026-12-13-directions/PICK.md` picked (Night Cockpit's call screen, Expressive Pulse's live-mode picture). The change is to the screen's look only. The screen sends the same three things it did (talk, end, allow the download). `CallUiState` gains `held`, which is set where the runtime already learns that a phone call has the audio; the engine sees nothing new. Synthetic bots and lines only (T-274).

Order of work: the screenshot test came first and ran on the old screen (`before/`). Then the criterion tests ran red on the old screen (`red-criteria.txt`), and then the design went in (`after/`).

**Look here first:** `side-by-side/<state>-<light|dark>.png`, each showing before (main `ae9da20`) on the left and after on the right, for `push-to-talk`, `hands-free`, `held` and `live`.

| # | Criterion | Proof | Red on the old screen | Result |
|---|---|---|---|---|
| 1 | `CallScreenScreenshotTest` exists first, light and dark, for push-to-talk, hands-free, held and live mode | `CallScreenScreenshotTest` (commit `82d8fe8`, before any design change) | n/a: it is the picture; its first run is `before/` | 8 images, `after/` |
| 2 | The face shows presence; the screen is in `BotTheme(bot)` | `CallScreenTest`: Listening while Burooj talks, Thinking while waiting for the bot, Speaking while it speaks, Offline while held (read from the face's `FacePresenceKey`); the screen's accent equals `withAccent(botColor(otto)).primary`; live mode shows Hermes's face over twice the bot's size, and a bot's line reads "Hermes · relaying Otto" | 7 failures: no face presence (the face was decorative), no `BotTheme`, no live picture | pass |
| 3 | The transcript follows the end only while Burooj is at the end, reusing the conversation's logic | `CallScreenTest` `the transcript stays where Burooj is reading …`: followed at the end; scrolled back, a new line leaves the line being read where it was; Jump to latest returns and the list follows again. The logic moved out of `Messages` into `ui/FollowEnd.kt`, which both now use; the conversation and Bot Chat tests pass on it | "line 042 of the call … is displayed": the old list jumped | pass |
| 4 | End call is full width at the bottom; labels are actions | `CallScreenTest`: End call spans the screen less its 16 dp margins and is the lowest control (push-to-talk, live, held); every clickable's label is one of Talk, Send, Send now, End call, Jump to latest, Download about N MB; the mode and gate chips are not clickable | passed before as well: a guard, since the old screen already met it | pass |
| 5 | The placeholder `StateColors` are replaced by theme roles | `grep -rn "Placeholder tones\|StateColors" app/app/src app/call/src` gives no match (exit 1). The chips' dots use `LocalRadioColors` `directMode` and `gateOpen`, the talk control uses `gateOpen` and `primaryContainer`, End call uses `error` | the old code had both | pass, and the screenshots |

Green run on the Mac lane: `CallScreen*`, `CallStatusLineTest`, `face.*`, `BotPresenceTest`, `HeldPresenceTest`, `Conversation*`, `BotChat*` and `FeedScreenTest` (117 tests, 0 failed). `FaceShapesTest` went red when Speaking first used Threebot's happy pose as it was (eyes 1.9 from the edge on the rose shape); the pose now sits 6 units higher with a smaller bob, and it passes.

Not checked here:
- The phone. This needs a device run, after 2 am, by the device runner. Recipe: install the debug build, start a call to Otto, then look at the screen in each of: talking (hands-free), waiting, the bot speaking, and held by a real phone call. Check that the face changes with each, the transcript stays put while scrolled back, and TalkBack reads the status line as it changes. The face's motion only shows on the device; the images are single frames.
- Live mode at runtime: no live mode exists yet, so only the picture is proven.
