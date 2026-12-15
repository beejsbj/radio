# T-294 follow-up: short windows, turning the phone, the largest text

From Sonnet's review of #28 (6343495914), three findings it marked non-blocking. Layout and saved state only; the call sends the same things it did. Synthetic bots and lines only (T-274). The images one folder up are T-294's own and are unchanged.

Order of work: the tests came first (`066f323`) and ran on main (`58337d6`). Four failed (`red-criteria.txt`), and the shots of main are in `before/`. Then came the fix; the shots are in `after/`.

**Look here first:** `side-by-side/<shot>-<light|dark>.png`, main first, this change second.

| # | Finding | Proof | Red on main | Result |
|---|---|---|---|---|
| 1 | Short portrait windows lose End call | `CallScreenReachableTest` (renamed from `CallScreenLandscapeTest`, same checks) at 360×500 dp, 360×420 dp and 360×640 dp at 2.0× text: End call ≥ 48 dp, on the screen, the lowest control; the talk control reachable above it, through 8 moments of a call. Shots `short-500-hands-free`, `short-420-push-to-talk`, `large-text-640-waiting` | 8.0 dp, 0.0 dp, 47.0 dp | pass |
| 2 | Turning the phone loses the reading place | `CallScreenTest` `turning the phone keeps the transcript where Burooj is reading`: scrolled back to line 3 of 30 at 800×360, then resized to 360×800, then a saved-state restore (`StateRestorationTester`, as an activity recreate does). Line 3 stays in view, line 30 out of it | "line 003 … is not displayed" at the resize | pass |
| 3 | At 2.0× text, a long name clips the left pane's status line | Shot `landscape-640-large-text-long-name` (640×360 dp, 2.0× text) | the name took three lines, the face was gone, the status line was cut mid-glyph | the name is one line and the status ends in "…" |

Green run on the Mac lane: every test in `dev.burooj.cockpitradio.ui`, 370 tests, 0 failed. That includes the conversation and Bot Chat tests, since `FollowEnd` is shared.

## What changed

- **Portrait.** The face, name, status and transcript now sit in a weighted column. Compose measures that column after the unweighted controls, so on a short screen it is what gives way, never End call. This closes the cause Sonnet named.
- **Short windows.** A window under 560 dp tall at the default text size gets a compact column. At larger text the limit scales with the font, so 360×640 at 2.0× counts as short. The compact column shows a 64 dp face beside the name and status, with the talk control in its compact form (72 dp, label beside it). Taller windows look exactly as before. This removes the `shortcut:` marker.
- **Turning the phone.** The transcript's list state and follow state are now created above the portrait/landscape choice, and `FollowEnd.following` is saved (`rememberSaveable`). A resize and a recreated activity both keep the place. The conversation screen shares `FollowEnd`, so it now keeps its place on rotation too.
- **Landscape left pane.**
  - The name is one line.
  - The name and status together take at most half the pane, ending in an ellipsis. The status line's semantics still carry the whole text, so TalkBack hears all of it.
  - The faces are left out when there is under 40 dp for them.

## Not checked here

- **The phone.** Device run after 2 am, by the device runner. Recipe:
  1. During a call, open split screen. End call stays full size at the bottom.
  2. Scroll the transcript back and rotate the phone. The same lines stay in view.
  3. Set the largest font. End call is full size in portrait and landscape.
- **A real activity recreate.** The test uses Compose's saved-state restore, not Robolectric's `ActivityScenario.recreate()`, because `CallContent` is a composable without an activity of its own. The saved state goes through the same `rememberSaveable` path.
