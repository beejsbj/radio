# T-224 round 2: reviews of 7ef95db (Hydrogen 6323271970, Opus 6323291182)

Each fix, its test, and how it was shown red. "Red" files are in this folder.

| Finding | Fix | Test | Red evidence |
|---|---|---|---|
| H1 hold-to-talk jams | `MicControl` keys its gesture on `Unit`, reads the latest lambdas, always reports a release; recorder abandons a stale recording even if a press never got its release | `VoiceMessageScreenTest` "holding the mic still sends the release when the screen recomposes under the finger"; `VoiceMessageTimelineTest` "a press that never gets its release does not wedge the recorder" (+ a guard that a held finger is still a hold) | `app-red-hold.txt` (screen test red on the old code), `call-red.txt` (recorder test red) |
| H2 + O3 old, synced or already-pushed replies play | `LiveReplyGate` + `playLiveReplies`: only a reply the live stream finishes after the screen came on, not heard, no call, private route; `heard_reply` table remembers replies a push spoke or announced | `LiveReplyGateTest` (7), `LiveRepliesTest` (8: catch-up, already pushed, return to the screen, route, call), `VoiceReplyStoreTest` (4: live vs catch-up and loadOlder pages, heard persists across restart), `PushHandlerVoiceTest` heard marking | gate and watcher mutation (time check removed; call check removed): `mutated-red.txt` |
| H3 + O2 reply plays over a call | `PushHandler` makes a voice reply a plain notification during a call; `ReplyPlaybackService` refuses to start; the watcher checks | `PushHandlerVoiceTest` (call running; older notification tapped during a call), `LiveRepliesTest` "while a call runs" | mutation (guards removed): `mutated-red.txt` |
| H4 refreshed notification loses tap-to-play | the play message is kept on the notification's extras and put back on `refresh()`, with the full text | `ReplyNotifierTest` (voice reply keeps tap-to-play and Open after refresh; a plain reply still opens Radio) | `app-red-1.txt` red on the old code |
| O1 busy bot interrupts its turn | decision documented, not changed (see below) | the queueing test is renamed to what it proves | n/a |
| H5 + O4 reply-kind race | kind noted before `handle_message`, forgotten if refused | `test_a_turn_the_gateway_starts_before_it_returns_...` (Hermes-backed), `test_a_forgotten_message_is_answered_as_text` | `plugin-red.txt` (bjslab, with Hermes Agent) |
| H6 + O5 mic opens after leaving the screen | a generation counter checked after `prepare()` | `VoiceMessageRuntimeTest` "leaving the screen while the models load never turns the microphone on" | `app-red-1.txt` |
| O6 release on pause | `LifecycleResumeEffect` instead of start | (lifecycle wiring; no Compose lifecycle test; see below) | not run |
| H8 missing models fail silently | `ReplyPlayer` reports a problem, the service posts a notification; `ReplyPlayerTest` covers playable and not playable | `ReplyPlayerTest` (3) | mutation (report removed): `mutated-red.txt` |
| H7 / O8 conflict with #29 | merged `origin/main`; kept both sections of `docs/dev.md`; replies and recording use `FeelStore`'s engine | the full suites on the merged tree | `final-gradle-tests.txt` |
| O7 `/voice` mode | not here: T-260 | | |

## Decision recorded for Burooj (reversible)

A voice message sent to a busy bot follows the gateway's busy-input setting exactly as a typed message does (Radio mirrors Telegram). On the live gateway that interrupts the running turn. The alternative, not built, is for the plugin to hold a voice message until the bot is idle. See `docs/dev.md`, "Voice messages", and the note on T-224.

## Not proven

- Nothing was run on a phone (no ADB, phone off Wi-Fi). The pause-release (O6) has no test: `LifecycleResumeEffect` is the platform's own pause hook and no existing test drives the activity lifecycle.
- No Hermes-backed test of Hermes Agent's real busy handling (it needs a running gateway runner); the renamed queueing test uses a stand-in and says so.
- The Hermes-backed tests run on bjslab from a real clone: `plugin-tests-bjslab.txt`.
