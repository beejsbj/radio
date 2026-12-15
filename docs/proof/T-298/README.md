# T-298: the judge stays out of the way while a conversation flows, proofs

Branch `t-298-flowing-turns`. Built and tested on the Mac with `radio-mac-gradle`. Nothing ran on the phone: each device proof below is **not run: device run after 2 am by the device runner**, with its recipe.

## What changed

With Burooj's voice enrolled, every hands-free turn used to wait for the judge before it was sent (`mustAsk` was true whenever the own-voice gate existed). Now, with the gate open, a turn that names no other bot is sent the moment it ends, and the judge is asked about it at the same time. The judge is still waited on where waiting buys something:
- a turn that names another bot;
- a turn said while the gate is closed;
- a "bye", because it ends the call;
- (round 2) any line said while the bot is still working on one of the call's turns. The gateway's interrupt mode would hand that turn over to it.

All the lines that wait on the judge, sent or not, sit in one queue (`JudgeQueue`). Verdicts are applied from its front only, in the order the lines were said, whatever order the answers come back in (round 2).

A sent line's reply waits for its verdict before it is spoken, for at most `JUDGE_TIMEOUT_MS` (4 s), after which the phone's rules decide. A reply never cuts another one: it waits for the one playing to end (round 2).

A "meant for the room" answer takes the turn back (`CallAction.TakeBackTurn`). Its reply is never spoken, its line leaves the call screen and the engine's mark window, it gets no timing, and the gate closes. "Working" isn't cued for a line still being judged.

## Round 2 (Opus's review of 3f1632a)

| Finding | Here |
| --- | --- |
| B1: a held line's verdict was applied before an older sent line's, so naming Rose could leave the gate closed, and a "bye" could end the call ahead of a room line | Fixed: one ordered queue (`JudgeQueue`). Tests: `a later line's verdict that comes first waits for the room line's, …`, `a "bye" whose verdict comes first doesn't end the call ahead of an earlier room line` |
| B2: a room line said while Otto works takes his turn over (interrupt mode) | Fixed by a provisional rule: a line said while the bot works on one of the call's turns waits for the judge. Tests: `a line said while Otto is still working waits for the judge, …`, `… goes when the judge says it's for him`. Where a taken-over run's reply lands: under the turn that started the run (the plugin publishes completion with the run's first message id), so after a take-back it is ignored, never spoken as another line's answer. Test: `a run that took over a later turn after a take-back is never spoken under the taken-back turn's ids` |
| N1: two replies let go at once, the second cut the first | Fixed: a reply waits for the one playing. Test: `a reply that comes while another plays waits for it instead of cutting it` |
| N2: cues for a line still being judged | "Working" is muted while a line is judged. "Needs a yes or no" can't be linked to a turn (the approval event carries no turn id); noted on T-218 for lane B |
| N3: a line pending at the end stayed in the transcript | A verdict that is in but not yet applied is applied as the call ends, so a room line is taken back. One with no verdict yet keeps its line |

Red first: `round2/red-before.txt`, the 6 timelines against 3f1632a with main merged: all 6 failed on their assertions.

## Round 3 (Sonnet's review of 3f1632a)

| Finding | Here |
| --- | --- |
| Code no test held: `lines.remove` in the take-back, `watched.clear()` at the end, the `parked` skip in `tick()` | `lines.remove`: `a "that felt off" after a take-back doesn't carry the room line` (fails without it). The clears at the end were dead (nothing reads the queue once the call has ended): removed. The `parked` skip is reachable since round 2's reply queue: a reply waiting behind one that plays for over three minutes would be given up as unanswered. Test: `a reply waiting behind a very long one isn't given up as unanswered` (fails without it) |
| The app's `TakeBackTurn` branch had no test | `CallRuntime.takenBack` and `takeBackLog`, tested in `TakeBackTurnTest`: only that line leaves the screen (the same words said at another time stay), and the log has ids, never the line |
| "Heard you" played for a line later taken back | A line sent at once is acknowledged at its verdict instead, never if it is taken back. Tests: `"heard you" waits for the verdict, …`, `"heard you" for a line sent at once plays when the judge says it was for the bot`. Cost: with the chain on, "heard you" comes up to 2.5 s later than before for such a line; with it off, at once, as before |
| The device recipe sent paid turns, and couldn't reach the take-back | Recipe 1 is now a free dry run and says the take-back is out of its reach; the real-turn version is Recipe 1b, marked as needing Burooj's yes |
| T-301's stop route | #37 was still open in this round; wired in the next (below) |
| N5: a take-back left its own "no answer" chip | Cleared with it. Test: `a take-back clears the "no answer" chip its own line left` |
| N6: doc drift | `idleEnd`'s comment and `docs/dev.md`'s "Costs" bullet corrected |

Red first: `round3/red-before.txt`, the 5 new timelines against 40cff52: the 3 for new behaviour failed on their assertions; the 2 for code already there passed, and each fails once its line is taken out (checked by removing it).

## T-301 wired (after #37 merged)

| Item | Here |
| --- | --- |
| Stop the taken-back turn's run | The engine asks for `StopBotTurn(bot, turnId)` at the take-back when the turn has started, and at its `turn.started` when it hasn't (the route needs the id). It asks even when the reply already came: a completion may be a follow-up's (T-320), and "already finished" is the route's own answer. The runtime calls `stopTurn` once; a 404, 503 or 501 is logged by ids and never retried. The `shortcut:` is gone. Tests: `a line taken back before its run started is stopped when it starts`, `a line taken back after its reply came is still stopped by its id`; `TakeBackTurnTest`: `a taken-back turn's run is stopped by its id, once`, `a run already over, unknown, or not stoppable is logged and left` |
| Merged main (#37, #38, #40) | Two timelines adjusted, marked in the tests: the takeover guard's run never starts, so it is taken back with no stop; T-283's `a gate the judge closed stays closed after a phone call's hold` now sees its room line reach Otto and be taken back (its point, the later unnamed line never leaving, holds) |
| Live voice (#36) | Still open. Whichever lands second adds the guard: no fast send while the call's voice is Live, since the live voice can't take a turn back |

## Round 5 (Opus's and Sonnet's re-checks of bc8ec89: ready; two one-line fixes before landing)

| Item | Here |
| --- | --- |
| N3: a room line reached Otto on End | `settleForTheEnd` uses a held line's verdict when it is in, waiting behind an earlier one, instead of the phone's rules (which always say "for a bot"). Test: `a line the judge already called for the room is not sent when End comes before the earlier verdict`. Red before the fix (`round5/red-before.txt`) |
| N1: the stop was cancelled at the call's end | The runtime sends the stop on `sends`, the scope that outlives the call (`CallRuntime.stopOutlivingTheCall`), not the call's scope that `finish()` cancels in the same batch. Tests: `TakeBackTurnTest`'s `a stop sent in the batch that ends the call still leaves the phone` (red with the call's scope, where the runtime launched it before), and the engine pin `a room line taken back as "Otto, bye" ends the call has its stop emitted before the end` |
| Known gaps, named, not fixed | N2: a call that ends before the room line's run starts never stops that run. A typed message sent in the same seconds joins the room line's run (contract v0), so the stop ends it too. The stop doesn't reach after a 503 (not retried) or in the N2 case |
| Contract basis | "Voice turns never join a running turn" and "an id retires at the next dequeue" come from #37's stand-in gateway tests. No real bot turn has run against them yet |
| Renames | The takeover guard is now `a completion that arrives under a taken-back turn's ids is never spoken as a later line's answer` (the T-320 case); T-283's message says "the unnamed line after the hold never leaves" |
| Green | `:call:test` 329/0; `:app:testDebugUnitTest` 1214/0 (`round5/tests-final.txt`) |

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| A flowing turn isn't held | `FlowingTurnsTimelineTest`: `a flowing turn that names no bot is sent before the judge answers` (sent at 3,050 ms; the judge answers at 5,550 ms), `follow-ups in a flowing conversation are each sent at once`. Switch-off: with the old `mustAsk` restored, 8 of the 11 tests go red | passed |
| Verdicts in order; lines said while the bot works wait; replies never cut each other (round 2) | `FlowingTurnsOrderTimelineTest`, 6 timelines | passed |
| Switching still waits | `a turn that names another bot still waits for the judge` (sent at the judge's answer, 5,550 ms), `… goes by the phone's rules when the judge is too slow` (at the 4 s limit), `a turn that reopens a closed gate waits for the judge`; `SwitchingBotsTimelineTest` (T-215) unchanged and green | passed |
| Turning away still closes the gate | `turning away to the room after the turn went takes it back and closes the gate` (the run is stopped at the judge's answer, no reply plays, the line leaves the transcript, the gate is closed); `… even when the judge answers before the bot`; `an unnamed line sent after turning away, before the judge said so, is taken back too` | passed. The run is stopped by its id (T-301, below) |
| The own-voice check still applies | `the own-voice check still applies to flowing turns`; all of `OwnVoiceGateTimelineTest` | passed |
| Measured: extra latency, chain on (2.5 s) vs off, under 50 ms | `measured - a flowing turn is sent no later with the judge's chain on than with it off` | passed: **0 ms** (3,050 ms both ways). On main: **2,500 ms** (5,550 against 3,050) |
| On the phone: flowing turns aren't held | Recipe 1 | not run: device run after 2 am by the device runner |
| `proof: human`: turning to someone in the room, chain on | Recipe 2 | not run: needs Burooj, and his yes to turn the judge chain on (it bills) |

Red first: `FlowingTurnsTimelineTest` against the unchanged engine (with only the new action type and the harness's support for it): 8 of 11 failed on their assertions, `expected:<[3050]> but was:<[5550]>` and `extra latency 2500 ms must stay under 50 ms`; the 3 that passed are the guards (switching waits, rules on timeout, the own-voice check), which held before and must still hold.

Two older T-216 timelines changed on purpose, each marked `T-298` in the test:
- `the gate closes when the judge hears Burooj turn to someone else`: the line to the room now reaches Otto and is then taken back. Before, it never left the phone except to the judge.
- `Burooj's own "send now" just after another voice still sends`: sent at 6,350 ms, not 6,750 ms, without the judge's 400 ms.

## Remaining cost (for Burooj)

With the judge chain off (the default), nothing changes but the wait. The phone's rules never hear a turn away (their answer is always "for a bot"), so the old wait bought nothing there: one round trip to bjslab per turn, for an answer that was always yes. The costs below apply only once the chain is on.

- **A line meant for the room reaches the bot before the judge can say so**, when the bot isn't working on one of the call's turns. Before, it went only to the judge. Now the bot receives it and may act on it: tools that need no approval run, memory is written, and the bot's conversation keeps the line and its reply. Since T-301 the run is stopped at the take-back, by its id, and only that turn (the bot's subagents and other work go on). It stops at the agent's next check, so what it did before then stands. Approvals still guard anything that needs one.
- **Work Radio can't see.** If the bot is busy with something from elsewhere (Telegram, a scheduled job, a Bot Chat delivery), the line takes that work over, as any turn Radio sends would. The difference is that this line wasn't meant for him.
- **A named line right after a take-back** gets its own turn: voice turns never join a running one (contract v0, T-301). Before T-301 such a line could take the room line's run over and go unanswered by voice. The guard stays: a reply that comes under a taken-back turn's ids is never spoken (T-320: a completion may arrive under an earlier turn's ids). Not yet seen on the phone.
- **Lines said while the bot works wait for the judge**, up to 2.5 s with the chain on, as before T-298. The common case, a follow-up after the reply has ended, keeps the win.
- **A reply can wait.** It waits for its line's verdict when the bot answers faster than the judge (up to 2.5 s with the chain on, at most 4 s), and for any reply already playing.
- **Billing is unchanged.** The judge is still asked about every hands-free turn with a voice enrolled, as under T-216.

## Recipe 1: flowing turns aren't held (device runner, free)

A dry run: the call plays synthetic WAV files in place of the microphone and never sends a turn to a bot, so nothing is billed (`proof_audio`, the same route as T-213's and T-214's proofs). It shows the wait, nothing more. **With the judge chain off, the take-back can't happen at all** (the phone's rules never hear a turn away), so this recipe never reaches it; that is Recipe 2's job.

Needs the S23+ on ADB (`cockpit handbook s23+/capabilities`), the phone lock on bjslab, and a debug build of this branch. One synthetic voice throughout, never a recording of Burooj. The judge chain stays off.

1. Keep Burooj's voice print: `adb shell run-as dev.burooj.cockpitradio cp no_backup/own_voice/voice-print.json no_backup/own_voice/voice-print.json.keep` (if it says there is no such file, there is none to restore in step 7).
2. On the Feel page, tap "Enrol my voice" and play the passage from a laptop about a metre away in one synthetic voice (for example macOS `say -v Samantha`).
3. Make two WAVs in that same voice, 16 kHz mono 16-bit (`say -v Samantha -o a.wav --data-format=LEI16@16000 "what time is it"`, and `b.wav` with "Rose, what's for dinner"). Push each to its own folder: `adb push a.wav /data/local/tmp/`, then `adb shell run-as dev.burooj.cockpitradio sh -c 'mkdir -p files/t298a && cp /data/local/tmp/a.wav files/t298a/'`; the same for `b.wav` into `files/t298b`. One line per call: in a dry run no turn is ever answered, so a second line in the same call would come while the first still counts as being worked on, and would rightly wait for the judge.
4. `adb logcat -c`, then start the first call: `adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto --es proof_audio t298a`. It ends by itself a moment after the line's turn ends; the turn's timing is logged as the call ends.
5. `adb logcat -d -s RadioTurnTiming | grep turn-timing`: one line, with **`judgeWaitMs=0`** (sent the moment it ended). If there is no line, check `adb logcat -d -s RadioCall` for the stretch being turned away as another voice: the print didn't match the files played straight into the call; enrol again with the laptop closer and repeat.
6. The same for the second call (`--es proof_audio t298b`): one line, with `judgeWaitMs` above 0, because it names another bot and waits for the judge (one round trip to bjslab with the chain off). Record the two numbers here, never the words.
7. Put Burooj's print back: `adb shell run-as dev.burooj.cockpitradio cp no_backup/own_voice/voice-print.json.keep no_backup/own_voice/voice-print.json`, remove the `t298a` and `t298b` folders, then `adb shell am force-stop dev.burooj.cockpitradio`. Open the Feel page and check that it still says he is enrolled.

### Recipe 1b: the same with real turns (**needs Burooj's yes**)

This one sends three real turns to Otto and Rose, which their models bill, so the device runner skips it unless Burooj says yes. As Recipe 1, steps 1 and 2, then a hands-free call with Otto (step 4 without `proof_audio`). In the same synthetic voice, say "what time is it"; when Otto has answered, "and what's the weather tomorrow"; when he has answered again, "Rose, what's for dinner". Expect three `turn-timing` lines: the first two with `judgeWaitMs=0`, the third above 0; and no "taken back" line in `RadioCall`. Restore the print as in step 7.

## Recipe 2: turning to someone in the room, chain on (`proof: human`)

Needs the judge chain on, which bills each judged line, so it needs Burooj's yes (`docs/dev.md`, "Switching bots by name").

1. Enrolled, chain on. Start a hands-free call with Otto, ask him something, and let him answer.
2. Turn to someone in the room and say one sentence to them ("can you grab the door?").
3. Expect: Otto's answer to it is never spoken; the line appears on the call screen for up to about 2.5 s, then leaves it; the screen says "Say a bot's name to talk again"; `adb logcat -d -s RadioCall | grep "taken back"` shows one line, and a "taken back: run … stopping" (or "already finished") line follows it. Otto's conversation still holds the line, and whatever he answered before the stop.
4. Say "Otto, are you there?": the gate opens and Otto answers.
