# T-253: the call notification follows the bot after a switch

After "Rose, what's for dinner" on a call with Otto, the call screen followed Rose but the ongoing-call notification still said "Call with Otto". The service built the notification from the name the call began with and never looked again.

## What changed

- `CallService.begin` follows the running call's `state.botName` (`followCallBot`) and posts the notification again under the same id (`NotificationManager.notify`) when it changes. It does not call `startForeground` again, so the foreground-service types (T-216, T-220 touch them) are left alone.
- The follower (`NotificationFollow`) has one lock around each post and around `end()`; `onEnded` and `stopNow` remove the notification only after `end()` returns. A call ends on a background thread while a switch posts on the main one, and a bare `cancel()` could leave a post in flight that lands after the notification is gone (PR #48 round 2, Hydrogen).
- Folded in from PR #34's re-check: the `HandsFreeTurns.kt` doc said a counted phrase is taken off the turn's text without the 2 s limit; it now says a "send now" more than `LATE_HIT_MS` after the transcript still acts but keeps its words. Comment only.

## Criteria

- The title follows the bot after a switch and after switching back: `CallNotificationFollowsBotTest` "a switch to another bot, and back, each change the notification". Red first with the follower stubbed to do nothing (it showed none); green now.
- A state change that leaves the name alone does not repost: "a state change that leaves the name alone does not repost the notification".
- After the call has ended a late switch shows nothing: "once the call has ended a late switch shows nothing" (the follow job is cancelled).
- On the phone: `not run: no ADB (phone off Wi-Fi)`. Recipe: start a call with Otto, say "Rose, ..." (or tap the switch), read the notification from the app's side (`adb shell dumpsys notification --noredact | grep -A3 cockpitradio`, not the shade), see "Call with Rose"; switch back, see "Call with Otto".

## Not done

- The service-level wiring (`begin` starting the follower, `onEnded` stopping it) is not under a unit test: a real `CallRuntime` needs a backend and a voice. The seam test holds the behaviour; the wiring is for the phone run.
- The notification still reads "Direct mode" as its text whatever the mode.

## Proof (final commit)

- `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest` on the Mac lane (bjslab's slot was held by another job): app 558, call 142, speech 15; 0 failures. `assembleDebug` (own run): BUILD SUCCESSFUL.
- Red: with `followCallBot` stubbed to do nothing, "a switch to another bot, and back..." failed (nothing shown); the other two pass on the stub as they assert nothing is shown.
- Phone: `not run: no ADB (phone off Wi-Fi)`.

## PR #48 round 2 (Hydrogen 6325452498)

- **Blocker: the notification could be re-posted after the call ended.** `NotificationFollow` takes one lock around each post and around `end()`, so `end()` waits for a post that is running and none starts after it; the notification is removed only after that. `NotificationFollowTest` "an end waits for a post in flight, and removes the notification after it": red with the lock removed (the old cancel-only end), green with it; "a switch after the end posts nothing"; "ending twice stops twice but never posts again".
- **Wiring coverage:** the seam test drives the same class `CallService.begin` creates (`NotificationFollow(scope, runtime.state.map { it.botName }, notify)`), switches, then ends from another thread with a post blocked inside. A real `CallRuntime` in `begin` still needs a backend and a voice, so `begin` itself is not driven.
- **Merged `origin/main`** (#42 landed): `CallService.kt` conflicted in `stopNow()` and `begin()`; kept #42's `setStarting`/`Calls` behaviour.
- Final run (Mac lane): app 588, call 161, speech 17; 0 failures. `assembleDebug`: BUILD SUCCESSFUL. Phone: `not run: no ADB (phone off Wi-Fi)`.
