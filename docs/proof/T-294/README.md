# T-294: the call screen in landscape, faces that stay themselves, one TalkBack voice

Follow-up to T-289 (#24), from Sonnet's review of it. The change is to the call screen's layout and semantics only; the screen sends the same three things it did (talk, end, allow the download). Synthetic bots and lines only (T-274).

Order of work: the tests and the screenshot test came first (commit `218f03c`). They ran on main's screen: six tests red (`red-criteria.txt`) and the shots in `before/`. Then the change went in, and the same tests pass; the shots are in `after/`.

**Look here first:** `side-by-side/<shot>-<light|dark>.png`, main's screen (`2b9fcc0`) first and this change second: stacked for landscape, side by side for portrait.

- Landscape, 800 by 360 dp: `landscape-push-to-talk`, `landscape-hands-free`, `landscape-live-waiting`
- Landscape, 640 by 360 dp: `landscape-640-hands-free`
- Waiting and no answer (portrait): `waiting`, `no-answer`, `live-waiting`

| # | Criterion | Proof | Red on main | Result |
|---|---|---|---|---|
| 1 | Landscape: End call at least 48 dp tall, on the screen and the lowest control; the talk control reachable | `CallScreenLandscapeTest` at 800×360 dp, 640×360 dp, and 800×360 dp at font scale 1.3, each through eight moments of a call (push-to-talk, hands-free, no transcript, live waiting, no answer, held, download consent, a problem shown). Screenshots light and dark | "in Listening: End call is 0.0 dp tall, wants 48" at all three | pass |
| 2 | Waiting and no answer keep the bot's character; the state is a badge | `CallScreenTest` `waiting and no answer, the faces keep their character…`: the face draws a pose, not a fold (`FaceDrawnKey`), still reports the presence (Thinking, Failed), and wears a badge, for the large face and for live mode's small one. Screenshots `waiting`, `no-answer`, `live-waiting` | "call face in Waiting drew "thinking", a fold that hides the character" | pass |
| 3 | `held` follows the phone call | `CallServiceCallAudioTest` `a phone call that came while the call was still starting…` now asserts `state.value.held` through hold, resume and a second hold | Today's code already sets `held`, so the test was proven by removing CallRuntime's two `held` updates: "the screen's state says held". The removal was then undone | pass |
| 4 | One TalkBack voice | `CallScreenTest` `TalkBack hears the bot and its state once…`: the faces have no content or state description, no node has a state description, and the one live region is the status line, with its words (direct, and live while waiting) | "call face has no words of its own expected null, but was:<[Otto]>" | pass |
| 5 | Nits | Unused `rememberHeldPresence` in live mode: gone (`Faces` holds only what each branch shows). Top fade: drawn only once something is scrolled above, so a short transcript's first label is never dimmed. Talk control: circle and cookie now morph (`Morph` with the motion scheme's spatial spring, fitted to the control) | n/a: code changes, seen in the shots | done |

Green run on the Mac lane: `CallScreen*` (the T-289 tests included), `CallServiceCallAudioTest`, `face.*`, `BotPresenceTest`, `HeldPresenceTest` and `CallStatusLineTest`. 66 tests, 0 failed. CI runs the whole app suite.

## The landscape layout

When the screen is wider than tall, it splits in two:
- **Left pane (42 %):** the chips (they wrap if the pane is narrow), the face sized to the room the words leave (at most 152 dp), the name and the status line.
- **Right pane (58 %):** the transcript takes what is left, then the talk control, then End call, full width of its pane, at the bottom.

In landscape the talk control is 72 dp with its label beside it rather than under it, and the download's button is 56 dp. Portrait is laid out as before. The cost: at 360 dp tall the transcript shows two or three lines. Locking portrait was not needed.

## Provisional decision: the call's face keeps its character (evening review item E)

Burooj's call. Taken provisionally so the call screen never loses who he is talking to.
- **What:** on the call screen, a face that would fold keeps a pose (`BotFace(keepCharacter = true)`, `characterPose`). Thinking folds into a planet between dots; Failed folds into a "!". Instead, thinking leans in as Working does, and no answer stands still. The state shows as a badge at the face's top right: three dots on the accent's container while waiting, "!" on the error colour on no answer. The badge is drawn, not typeset, so large text can't push it off the face. As before, the no-answer alert settles after its four seconds.
- **Where:** the call screen only. The top bar and the bot list still fold, as item E found them; the badge is there to reuse if Burooj wants it everywhere.
- **Why:** waiting is the longest part of every turn. A driver glancing at the screen should see Otto, not a 20 dp planet.
- **To reverse:** in `CallScreen.kt`, `CallFace`, pass `keepCharacter = false` to `BotFace` and drop the `PresenceBadge` line. The faces fold as T-289 had them.

## Not checked here

- **The phone.** It needs a device run, after 2 am, by the device runner. Recipe:
  1. Install the debug build and start a call to Otto.
  2. Rotate the phone to landscape. End call stays visible, full width of the right half, and ends the call.
  3. Rotate back; the call carries on.
  4. In landscape, wait through a turn: Otto stays Otto with three dots.
  5. With TalkBack on, the status line is read as it changes, and the face is not read.
- **Motion.** The talk control's morph and the face's pose change show only on the device. The images are single frames.
- **Split screen.** Portrait shorter than about 600 dp still uses the one-column layout, which can squeeze End call. Not a phone-in-a-mount case; `shortcut:` noted in the PR.
