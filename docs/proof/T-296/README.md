# T-296: call screen and Feel page leftovers

Text that clipped at large font sizes, dark-mode chip contrast, and the missing tests, from the reviews of #24, #26, #28 and #30. Synthetic bots and lines only (T-274). Images are Robolectric's drawing, not the phone's.

**Look here first:** `side-by-side/<shot>-2x-<light|dark>.png`, main on the left, this change on the right. All sizes: `before/` (main 4ad374f) and `after/`, at 1×, 1.3× and 2× text, light and dark (`LargeTextScreenshotTest`). The red runs are in `red-criteria.txt`.

| # | Item | Proof | Red on main | Result |
|---|---|---|---|---|
| 1 | An error message clips at 2× | `LargeTextTest`: the error whole, no glyph cut, in 7 window sizes at 1.3× and 2×. Shots `call-error-*` | "Not sent: the conn…" (ellipsized, hidden or cut) in 6 sizes | shown whole |
| 2 | A long bot name hides what the call is doing | `LargeTextTest`: the status line shows "speaking", "Asking", "No answer" before any ellipsis; `CallStatusLineTest` for the short name. Shots `call-long-name-landscape-*`, `call-square-long-name-*` | "Bartholomew the Allotment Planne…" | "Bartholomew is speaking"; TalkBack hears the whole line |
| 3 | Compact mode at 1.3× | `CallScreenReachableTest` at 320×480, 360×360, 360×300 with 1.3× text (End call ≥ 48 dp, lowest, on screen; talk control reachable), plus those sizes in `LargeTextTest` | reachable: green on main; text: the error ellipsized or hidden at all three | pass |
| 4 | Rotation: a real recreate | `CallScreenRecreateTest`: `ActivityScenario.recreate()` into portrait, the call drawn again in the new activity; line 3 of 30 stays in view | green on main (#30 fixed it); goes red with `FollowEnd.following` not saved | pass |
| 5 | Nits (unused `rememberHeldPresence`, the top fade, the talk control's morph) | Done in #28 (T-294 README row 5) | n/a | nothing to do |
| 6 | Chip contrast in dark mode | `ChipContrastTest` (WCAG ratio, both palettes, printed) | green on main | text passes AA; see below |
| 7 | LoadingMark animates with motion on | `ReducedMotionTest`, both ways | green on main; red with the mark frozen | pass |
| 8 | The share-picker README | `docs/proof/T-292/README.md` corrected: 3 of 4 pairs differ in an 18×14 px patch, a face's random blink | n/a | fixed |
| 9 | The slider has no test | `FeelScreenTest`: one drag is one change, kept on a 100 ms step, the label follows; TalkBack's adjust keeps the nearest step | green on main; red (11 changes) with a change on every move | pass |
| 10 | Timing chips; the row-or-stack rule at 360 dp | Chips: not built (Burooj's taste, see T-296). Rule: `LargeTextTest` at 360 dp, 1.3× and 2×: each label whole, never split mid-word. Shots `feel-360-*` | "Hands-fr / ee", "Push-to / -talk", "Superto / nic 3" at 2× | stacks when a label won't fit |

## Contrast (item 6)

| | light | dark |
|---|---|---|
| Feel label on an unchosen button | 13.50:1 | 14.19:1 |
| Feel label on the chosen button | 6.90:1 | 6.80:1 |
| chosen button against its card | 6.12:1 | 6.32:1 |
| unchosen button against its card | 1.13:1 | 1.20:1 |
| call chip label | 14.01:1 | 15.69:1 |
| call chip against the page | 1.16:1 | 1.17:1 |

Every label passes WCAG AA for text (4.5:1) by a wide margin, and the chosen state stands from the card above WCAG's 3:1 for non-text. What Opus saw in dark mode is the unchosen button against its card, 1.20:1: a tonal step, as Material 3's own surfaces are. Whether it should stand out more is a look, and stays Burooj's call (on T-296).

## What changed

- **Call screen** (`CallScreen.kt`, `WhoAndHow`): the name, status line and any problem get whole lines by priority, measured at their real width: the status line's first line, then the problem, then the name, then the rest of the status. Each text fits, ends in an ellipsis at a line's end, or gives way whole; a glyph is never cut. A long bot name is said by its first word in the status line, and the line's content description carries it whole for TalkBack. Where nothing fits (a 360×360 window at 2×), the status keeps its live region at no height. The compact row may take half a short window (was 0.3), and the landscape pane no longer caps the words at half its height; the face takes what is left.
- **Feel** (`FeelScreen.kt`): a choice is a row only while every label fits its button on one line at the current text size (measured, with the button's own padding); otherwise it stacks. At 1× and 1.3× on a 400 dp screen the page is pixel-identical to T-292's.

## Not checked here

- **The phone.** Device run after 2 am, by the device runner. Recipe: set the largest font; start a call with a bot whose name is long; make a send fail (airplane mode during a push-to-talk turn). The error is shown whole and the status line says what the call is doing. Open Feel: no label splits mid-word. Rotate during a call: the transcript keeps its place.
- **The slider by touch, in a test.** A gesture on a slider's exact edge pixel inside the card's clip doesn't land under Robolectric (a bare Material slider in a padded Surface does the same), so the test drags from its middle.
