# T-269 slice 1: the conversation reads like a chat

Radio's conversation now takes T3 Code's mobile chat look (MIT, ported at `pingdotgg/t3code@ef54fc1`; see `THIRD_PARTY_NOTICES` and ADR 0005).

## Pictures

| Before (T-222) | After (this slice) |
|---|---|
| `../../T-222/conversation-light.png` | `light.png` |
| `../../T-222/conversation-dark.png` | `dark.png` |

`ConversationScreenshotTest` draws both "after" pictures from `ConversationFixture` under Robolectric and writes them to `app/app/build/screenshots/T-269/slice-1/`. The pictures here are copies from the full run at `54e1c19`.

## Evidence

- `notices-red.txt`: `NoticesTest` at `4a27c4e`, the test alone. 4 tests ran, 2 failed with "THIRD_PARTY_NOTICES is missing". The other two had nothing to check yet: no file had a header and no string said "T3".
- `tests-green.txt`: the full run on the Mac lane, `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: 568 + 142 + 15 tests at `54e1c19`, and 575 + 150 + 15 at `cc13509` after merging main, no failures either time, including every suite the brief names.
- `assemble.txt`: `assembleDebug`, run on its own.
- `chatlook-mutants.txt`: `ChatLookTest` fails against a copy button that never writes the clipboard, and against an entrance rule that counts history as new.

## `proof: human`: Burooj compares Radio with T3 Code side by side

Not run: the phone is off Wi-Fi tonight, and this needs Burooj.

1. Install this branch's debug APK on the S23+ (`app/install-on-phone.sh`, as `cockpit handbook s23+/capabilities` describes; the merge agent's build after landing does the same).
2. Open T3 Code's mobile app on the same phone, in the same light or dark mode as Radio.
3. In Radio, send Otto one message that brings back:
   - a long reply, several paragraphs with a heading and a list;
   - one fenced code block with a language, such as "Show me a 10-line Kotlin function that retries a request";
   - a few tools, such as "Check the disk use on bjslab and tell me the top three folders".
4. In T3 Code, ask any thread for something similar.
5. Hold the two side by side and compare:
   - the bot's reply is plain text with no card in both;
   - Burooj's message is a quiet grey bubble on the right;
   - the type is DM Sans in both;
   - the code block has a header with the language and a copy icon, in the theme's colours;
   - the spacing: a reply that ends a turn has more room under it;
   - new rows fade in.
6. Tap the code block's copy icon. It should give a light buzz and show a check for about a second, and the code should paste elsewhere.
7. Say whether the chat still feels lame, and which difference is the most jarring. That orders slice 2 onwards.

## Not in this slice

- Tools still show one row each. Slice 2 folds a turn's tools into one "Worked for" row.
- There is no copy, share or read-aloud row under a reply (slice 3), and no jump-to-latest button (slice 4). The composer is unchanged (slice 5).
- The "Said in a call" bubble and the approval and question cards keep their old look.
