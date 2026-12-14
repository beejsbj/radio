# T-269 wave 2, builder B: the composer, message actions and failure states

Branch `t-269-wave2-b`, from `t-269-chat-slice-1` with `origin/main` merged in. Everything here ran on the Mac lane
(`radio-mac-gradle`), under Robolectric. Nothing ran on the phone: ADB can't reach it today.

## What changed

| Area | Now |
|---|---|
| Composer (`ui/Composer.kt`) | One card, 27 dp round with a hairline border. A **+** on the left turns 45° while its menu is open: Photo, Camera, File, and Voice message. On the right is **one round button**: the mic while the field is empty, a filled Send (an up arrow on the accent, which C's `BotTheme` makes the bot's colour; drawn 40 dp, touched at 48 dp) once there are words or files, and a stop square while recording. It changes over in the theme's fast motion. Send gives a light haptic. |
| Dictation | While Burooj records, the field becomes a waveform (3 dp bars on a 5 dp pitch, a sample every 70 ms, the oldest fading) with the words so far under it, and the + becomes ×, which throws the recording away. The phrase listener's line ("Listening for …") and problems sit in one quiet line above the composer. |
| Holding a message (`ui/MessageActions.kt`) | A hold of Android's long-press time on Burooj's message, a reply, a voice message or a call turn shrinks it toward 0.96 (after 120 ms, so a scroll never makes it flinch) and opens a sheet with a long-press haptic: **Copy** (light haptic), **Read aloud** (a bot's words, in the bot's voice), **Select text** (the whole message, selectable) and **Share** (Android's share sheet). TalkBack gets the same as its long-press action. Tools, cards and notices have no hold. |
| An unsent message | Its reason in red, with a mark, then **Edit**, **Discard** and **Retry**. Edit puts the words back in the composer and lets the refused message go; a message with files stays, so its files aren't lost, and Burooj can still discard it. Discard is #50's (T-251), with its confirm dialog that names the files. |
| A failed turn | The notice is red with a mark. The latest one offers **Retry**, which sends the same question again as a new message, once. After a backend restart the button says **Ask again**, since nothing failed as such. Other notices (a cancelled turn, a discard) are quiet grey. |

### When Retry is held back

- **An unsent message.** In Radio a message is marked not sent only when the backend refused it for good (`Outbox.drainMessages`), so nothing went through, and Retry keeps its id, so it can't arrive twice. A message whose fate is unknown (a send cut off mid-way) is never marked: it stays "Sending" and the outbox repeats it under the same id by itself. So "Sending" offers no Retry.
- **A failed turn** (`turnRetry`): no Retry while the bot is working; once anything was said after the notice; when the question isn't confirmed delivered; when it had files (the phone no longer has a delivered message's files, so a retry would quietly drop them); for a call turn; and for a cancelled turn, which was stopped on purpose. A backend restart that cut a reply off counts as failed.
- **Which question it asks.** The backend names the message a turn is for, on `turn.started` and again on `turn.completed` (`client_message_id`). The store marks that message with the turn, and the notice carries the turn too. So with two questions sent, Retry asks the one whose turn failed, not the latest, and a turn that no message on the phone started gets no Retry. A restart's notice has no turn. It means the one question asked since the bot last spoke, and gets no button when two are waiting, because either could be the one that was cut off.

## Proof

| Criterion | Proof | Result |
|---|---|---|
| One button: mic when empty, Send with words, stop while recording | `ComposerActionsTest`: `the button is the mic…`, `typing turns the mic into Send…` | passed |
| + menu with photo, camera, file and voice message | `ComposerActionsTest`: `the plus offers a voice message…`; `AttachmentsScreenTest` unchanged | passed |
| A waveform while dictating; the + throws it away | `ComposerActionsTest`: `while recording the field becomes the waveform…`; `VoiceMessageScreenTest` unchanged | passed |
| Hold for the sheet: copy, read aloud, select text, share | `ComposerActionsTest`: hold, copy (clipboard), read aloud, select, share (the chooser intent), Burooj's own message, no hold on tools and notices | passed |
| A light haptic on copy and send, a long-press haptic on the hold | `ComposerActionsTest` with a recording `HapticFeedback` | passed |
| Unsent: the reason, Retry, Edit and Discard; no Retry while sending | `ComposerActionsTest`; `ConversationScreenTest`: `a message the backend refused for good…` through the real store and outbox, and #50's Discard tests | passed |
| Edit lets a text-only refused message go; with files it only refills | `ComposerActionsTest`: `Edit takes a refused message's words back…`, `Edit on a refused message with files…` | passed |
| Send is a 48 dp touch target | `ComposerActionsTest`: `Send is a full 48 dp touch target…`. It was already true: Compose widens the 40 dp button's touch area, so no code changed (`red-run-round2.txt`). | passed |
| A failed turn: a red notice with Retry, held back when it isn't safe | `ComposerActionsTest`: `turnRetry` cases and the screen; `ConversationScreenTest`: `a turn the store records as failed…` through the real store (round 2: its `turn.completed` now names the message, as contract v0's does) | passed |
| With two sent, Retry asks the one whose turn failed | `ComposerActionsTest`: `with two questions sent…`; `ConversationScreenTest`: `with two questions sent, the failed turn's Retry…` through the real store; `HermesBackendTest` reads `client_message_id` off both turn events | passed |
| A restart's button says Ask again | `ComposerActionsTest`: `a restart's notice offers Ask again…` | passed |
| Pictures of each new state, light and dark | `ComposerActionsScreenshotTest` → the PNGs in this folder | passed |
| The ported values are credited | `NoticesTest` (`Composer.kt` is listed in `THIRD_PARTY_NOTICES`) | passed |

**Red first:** `red-run.txt` (round 1) and `red-run-round2.txt` (round 2). The new tests ran against `5209a3c` (the composer moved, nothing else changed) with stubs that only supply the new names. 15 of 19 failed, each for its stated reason. The 4 that passed are guards the old code already met (no Retry while working, no Retry while sending, no hold on tools and notices) and the existing streaming test.

**The full lane:** see the PR body for the counts on the final commit.

### Pictures

`composer-and-failures/`, `failed-turn-retry/`, `dictating/`, `mic/` and `actions-sheet/`, each `light.png` and `dark.png`.
- Robolectric finds the bottom sheet's own window but draws it blank. So `actions-sheet/` draws the sheet's list (`ActionList`, the same composable the real sheet shows) in place, over a scrim, in the sheet's container. The behaviour tests open the real sheet.
- The waveform in the pictures is two seconds old, so most of it is still the resting row of dots.

### Not run

- **On the phone:** not run (no ADB, the phone is off Wi-Fi). Recipe for later: install the APK from this branch, open Otto, then:
  1. type a word and watch the mic become Send;
  2. tap + and pick Voice message;
  3. hold a reply for the sheet, and try Copy, Read aloud and Share;
  4. turn Wi-Fi off and send something;
  5. on a refused message, try Edit and Discard.
- **Burooj's verdict** (`proof: human`): not run, it needs Burooj.

## Not done, and why

- **Stop.** The button's third job needs a turn-cancel route, which contract v0 doesn't have (`docs/contract/v0.md`, "What v0 leaves for later"). `shortcut:` in `Composer.kt`.
- **Read aloud's speed.** Radio's voices have no speed setting; adding one means changing `VoiceFront`, which held PR #13 also changes. `shortcut:` in `MessageActions.kt`.
- **The waveform from the microphone's level.** The bars follow the recording and the arriving words, not the level, for the same `VoiceFront` reason. `shortcut:` in `Composer.kt`.
- **Swipe to reply.** Contract v0 has no reply reference.

## Sources

- **T3 Code** (MIT), values only: the composer's radius, border and growth, the filled send circle and its disabled fill, and the dictation bars. They came from the gap analysis's notes on `ThreadComposer.tsx`, `ComposerSurface.tsx`, `ComposerToolbar.tsx` and `ComposerDictationControl.tsx`. Credited in `Composer.kt`'s header and in `THIRD_PARTY_NOTICES`.
- **OpenBot:** ideas only, from the clean-room description (ADR 0003). No OpenBot code was opened. Those ideas are the one button with three jobs, the plus that turns, the hold sheet and its shrink, the failure line with Retry and Edit, and the failed turn's Retry.
- **Icons:** Material icons (Apache 2.0), as the existing ones.
