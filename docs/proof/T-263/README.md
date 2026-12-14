# T-263: follow-ups from PR #31 (T-224)

| Criterion | Fix | Test | Red evidence |
|---|---|---|---|
| The service stops with the start id it last handled; a start that arrives as the queue empties is played, not cut off | `ReplyPlaybackService` keeps `lastStartId` and stops with `stopSelf(lastStartId)` | `ReplyPlaybackServiceTest` "the service stops with the start id it last handled…": a reply is spoken and the service stops with id 1; a second start (id 2) arrives before Android has destroyed it; the reply is spoken and the next stop carries id 2 | `red.txt`: failed on the unfixed code (the stop carried no id) |
| Removing the screen's stop-hush wiring turns a test red | a test on the screen itself (`rememberVoiceMessages` got a player-factory parameter, default unchanged): a reply and a queued one are playing; a pause does nothing; a stop hushes the first and drops the second | `VoiceMessageStopHushTest` | `wiring-removed-red.txt`: with the wiring switched off the test fails (the reply is not stopped). It passes on the unfixed code, because the wiring already existed: only the missing test was the defect |
| Hush and the epoch check can't interleave | see below | `ReplyPlayerTest` "a hush that lands after the epoch check but before the voice starts…" | `red.txt`: failed on the unfixed code (the reply was left speaking) |
| "Couldn't speak" names the bot whose reply failed | the player says which bot it is working on (`currentBotId`); the service looks up that bot's name from the intents it has seen | `ReplyPlaybackServiceTest` "couldn't speak names the bot whose reply failed…": two bots' replies queued, speech models missing | `red.txt`: failed on the unfixed code (named the first bot) |

## The hush and the epoch check

The screen's player runs on `Dispatchers.Default` (`VoiceMessageRuntime.newScope()`), while `hush()` runs on Main (a lifecycle observer, a call watcher), so they can't be put on one thread without moving model loading onto Main. Instead the window is closed: `ReplyPlayer` checks the epoch again after the voice has started and stops it if a hush landed in between (a hush that arrives before the voice starts stops nothing). The `voice` reference is now volatile so `hush()` sees the one the worker made. The test makes the hush land inside `speak()`, which is the window, on a voice that, like a phone's, ignores a stop that comes before it starts.

## Results

Mac lane on the final code: `final-gradle-tests.txt` (app 559, call 142, speech 15, 0 failures); `assemble-debug.txt` OK. The plugin is untouched, so `plugin/test.sh` was not run.

## Not checked

Nothing ran on a phone (no ADB). `stopSelf(startId)` is Android's own mechanism for exactly this race; Robolectric records the id passed but does not ignore a stale stop, so the test checks that the right id is passed, not that Android drops the stale stop.
