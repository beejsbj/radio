# T-224 round 3: Opus re-check of 523fee5 (review 6323467978)

| Finding | Fix | Test | Red evidence |
|---|---|---|---|
| A pushed voice reply already playing keeps playing after a call starts (blocker) | `ReplyPlayer.hush()` stops what plays, drops the queue, and drops a request already taken off it; `ReplyPlaybackService` watches for a call and stops itself; the open screen's player does the same (`hushWhileCallRuns`) | `ReplyPlayerTest` (hush stops the playing reply and drops the queue; a later reply still plays; a call starting or already running hushes), `PushHandlerVoiceTest` (a call starts while a pushed reply plays and another waits: the service stops, nothing queued plays) | `red.txt`: 3 of 16 failed on behaviour (no-op stubs); `red-service.txt`: the service test failed with the stop-on-call line switched off, then restored |
| Extra 1: heard before playing | `PushHandler` records the reply heard before it starts playback | `PushHandlerVoiceTest` "marks the reply heard before playback starts" | `red.txt` |
| Extra 3: "Couldn't speak" shows the bot's id | shows the display name the push carried | not separately tested (a notification title) | not run |
| Extra 2: models reload on every pause | **not done** | | |

## Decision for Burooj (reversible)

When a call starts, a playing voice reply stops and the replies still queued are dropped. They stay in the conversation with play buttons. The alternative (hold the queue and speak it after the call) risks reading out stale replies once the call ends, and was not built.

## Not done, and why

Extra 2 (keep the speech models loaded when the screen pauses; unload on stop) changes what `closed()` does and would rewrite round-2 test assertions ("the recogniser and microphone are freed" on `closed()`). The brief said to skip it unless small. With the spoken trigger on, each pull of the notification shade still unloads and reloads the models.

Nothing ran on a phone (no ADB). Plugin untouched this round, so `plugin/test.sh` was not rerun.
