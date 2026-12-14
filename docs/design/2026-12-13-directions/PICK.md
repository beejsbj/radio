# Provisional pick (2026-12-13, overnight): Studio Lavender with Night Cockpit as its dark theme

**Status: provisional.** Burooj was asleep. The orchestrator picked this with two independent consultants (Claude Opus 5.5, which also reviewed this PR, and Claude Sonnet 5.5). Both reached the same hybrid on their own. Burooj re-picks after using the app; this file then records his pick and notes, and T-209's second criterion closes.

## The pick

Studio Lavender and Night Cockpit already share one layout across all four screens, in two palettes. So the app uses one layout, with both palettes defined as Material 3 colour roles, and Android's system dark mode switching between them. A later re-pick is then mostly a colour-token swap, not a rebuild.

- **From Studio Lavender (01):**
  - the base layout and the **light** colour scheme (Threebot's lavender: surfaces `#F9F8FD` / `#F2F0FB`, accent `#4F46C8`, ink `#1B1830`);
  - the bot list: pinned shelf, a single "needs attention" banner, search and "Call Otto" at thumb height at the bottom;
  - the conversation's cards;
  - the Feel page's connected button groups and timing chips.
- **From Night Cockpit (03):**
  - the **dark** colour scheme (canvas `#07070C`, cards `#12111D`, accent `#A97EFE`);
  - the green and amber state colours, each with a light-theme tone, and one meaning per colour (green: gate open; amber: direct mode);
  - the **call-screen layout in both themes**: mode and gate as labelled chips at the top, one large face, "X is speaking", a transcript where only the newest line is emphasised, secondary buttons "Hold on", "Send now", "That felt off".
- **From Expressive Pulse (02):**
  - the live-mode hand-off picture: Hermes's face large, the bot's face small beside it;
  - the "Hermes · relaying Otto" transcript label;
  - the inline voice message bubble (play control plus transcript) and the code block in chat;
  - the hint "Say 'Hey Otto' or tap to call".
- **Left out:** Expressive Pulse's fixed dark header over light screens (it fails in dark mode) and its bottom-bar "Call" tab (a call is a state, not a place).

**Cost of this pick:** Studio Lavender is the least expressive as drawn. Whoever builds rich chat (T-222) adds Material 3 Expressive shape and motion (button groups, a floating toolbar, shape morphing) where the stock components offer it.

## Corrections to carry into the build (don't copy these from the mockups)

1. **One conversation per bot.** All three mockups put Coach's question card inside Otto's chat. A bot's cards appear only in its own conversation; the bot list's banner points to them (story 51).
2. **"Gate" is a glossary word.** Sample data showing "Gate #4421" or a "Gate code" column becomes "Door code".
3. **The live voice always speaks as Hermes.** Studio Lavender's call screen tags the relayed approval "OTTO" and makes Otto the hero face; use Expressive Pulse's picture and label instead. Hermes never states something no bot reported (Studio Lavender's "River Rd looks clear"; story 29).
4. **Driving safety on the call screen.** End call is the dominant control, full width at the bottom. Mute is smaller and set apart from it. A button's label is an action only; status (such as "barge-in on") is shown separately. Approvals on the call screen are spoken, not tapped.
5. **Labels.** "Voice message", never "Voice msg" or "Hold voice". "End-of-turn", never "EOU". No "Live cues" (cues are pre-recorded, and "live" means live mode). No jargon badges ("T3 busy", "PR", "INSTANT", "LOCAL", "On-device"); show real states instead (Sending, Waiting for signal, Offline).
6. **No fake system chrome.** The "TAILNET 5G 88%" chip is a mock status bar, not app UI.
7. **Question cards start unanswered.** No pre-selected chips.
8. **Spec coverage the mockups missed:** the after-call "felt good / felt off" prompt (story 65), a voice message inline in the conversation (story 59), and the wake-listening switch on the Feel page (story 8).
9. **Out of spec:** the "Shift preset" chip. Leave it out unless Burooj asks for it.
10. **Type.** Use Material 3's type scale; the mockups' Inter font is a mock-up convenience, not a decision. *Overturned by T-269: DM Sans on Material 3's scale (see the next section).*

## T-269 slice 1 (2026-12-14): the conversation takes T3 Code's chat

Burooj asked for Radio's chat to look and behave like T3 Code's mobile chat ("T3code. But also openbot and threebot"), so where it is a design choice the conversation now takes T3 Code's default (ADR 0005). Four provisional decisions, each reversible:

1. **Burooj's messages** use a neutral bubble (`surfaceContainerHigh` with `onSurface`), T3 Code's default, not the accent. To reverse: set `MY_BUBBLE_ON_ACCENT = true` in `ConversationScreen.kt`.
2. **Bot replies** drop Studio Lavender's carded look: no surface and no border, the Markdown full width. This overturns "the conversation's cards" above. Approval and question cards stay cards. To reverse: wrap `BotReply`'s Markdown in a `Surface` again.
3. **Type is DM Sans**, as T3 Code uses, which overturns correction 10 below. Regular, medium, bold and italic are bundled (about 320 KB); semibold draws in bold, as T3 Code's does. To reverse: drop `typography = RadioTypography` in `Theme.kt` and the four files in `res/font`.
4. **The code block follows the theme**: a white panel in light and a dark one in dark, with T3 Code's syntax colours. This overturns "the code block in chat" from Expressive Pulse, which was dark in both. To reverse: restore the old `code*` values in `RadioColors`.

## How to reverse

Burooj picks another direction, or another mix, and this file is rewritten with his pick. Because both palettes are colour roles over one layout, changing the palette touches the theme files only. Changing the layout touches the screens T-222 builds.

## Sources

- Opus review and pick: https://github.com/beejsbj/cockpit-radio/pull/2#pullrequestreview-6318423794
- Sonnet consultant: its scores and "mistakes not to build" list are folded into the corrections above. Its scores: Studio Lavender 24, Expressive Pulse 23, Night Cockpit 23. Opus: 25, 22, 24.
