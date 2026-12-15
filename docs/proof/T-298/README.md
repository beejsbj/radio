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

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| A flowing turn isn't held | `FlowingTurnsTimelineTest`: `a flowing turn that names no bot is sent before the judge answers` (sent at 3,050 ms; the judge answers at 5,550 ms), `follow-ups in a flowing conversation are each sent at once`. Switch-off: with the old `mustAsk` restored, 8 of the 11 tests go red | passed |
| Verdicts in order; lines said while the bot works wait; replies never cut each other (round 2) | `FlowingTurnsOrderTimelineTest`, 6 timelines | passed |
| Switching still waits | `a turn that names another bot still waits for the judge` (sent at the judge's answer, 5,550 ms), `… goes by the phone's rules when the judge is too slow` (at the 4 s limit), `a turn that reopens a closed gate waits for the judge`; `SwitchingBotsTimelineTest` (T-215) unchanged and green | passed |
| Turning away still closes the gate | `turning away to the room after the turn went takes it back and closes the gate` (the run is stopped at the judge's answer, no reply plays, the line leaves the transcript, the gate is closed); `… even when the judge answers before the bot`; `an unnamed line sent after turning away, before the judge said so, is taken back too` | passed (engine). The backend run is not stopped yet: see "Remaining cost" |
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

- **A line meant for the room reaches the bot before the judge can say so**, when the bot isn't working on one of the call's turns. Before, it went only to the judge. Now the bot receives it and may act on it: tools that need no approval run, memory is written, and the bot's conversation keeps the line and its reply. The bot's run isn't stopped: the plugin has no route that stops one turn, and Hermes Agent's `/stop` also ends the session's subagents and background processes (`shortcut:` in `CallRuntime`; T-301 builds the route). Approvals still guard anything that needs one.
- **Work Radio can't see.** If the bot is busy with something from elsewhere (Telegram, a scheduled job, a Bot Chat delivery), the line takes that work over, as any turn Radio sends would. The difference is that this line wasn't meant for him.
- **A named line right after a take-back.** If Burooj names the bot while the room line's run is still going, his line takes that run over. Its answer comes back under the room line's turn, so it isn't spoken; the call plays "no signal" for his line, and the answer is in the conversation.
- **Lines said while the bot works wait for the judge**, up to 2.5 s with the chain on, as before T-298. The common case, a follow-up after the reply has ended, keeps the win.
- **A reply can wait.** It waits for its line's verdict when the bot answers faster than the judge (up to 2.5 s with the chain on, at most 4 s), and for any reply already playing.
- **Billing is unchanged.** The judge is still asked about every hands-free turn with a voice enrolled, as under T-216.

## Recipe 1: flowing turns aren't held (device runner)

Needs the S23+ on ADB (`cockpit handbook s23+/capabilities`), the phone lock on bjslab, and a debug build of this branch. Use a synthetic voice only, never a recording of Burooj. The judge chain stays off.

1. Keep Burooj's voice print: `adb shell run-as dev.burooj.cockpitradio cp no_backup/own_voice/voice-print.json no_backup/own_voice/voice-print.json.keep` (if it says there is no such file, there is none to restore in step 7).
2. On the Feel page, tap "Enrol my voice" and play the passage from a laptop about a metre away, in one synthetic voice (for example macOS `say -v Samantha`). Use the same voice for every line below.
3. Start a hands-free call with Otto: `adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto`.
4. In the same voice, say "what time is it". When Otto has answered, say "and what's the weather tomorrow". When he has answered again, say "Rose, what's for dinner".
5. End the call (`… -a dev.burooj.cockpitradio.action.END_CALL`), then `adb logcat -d -s RadioTurnTiming | grep turn-timing`. Expect three lines. **The first two show `judgeWaitMs=0`**: the turns were sent the moment they ended. The third shows the judge's wait, more than 0, because it names another bot. Record the three numbers here, never the words.
6. `adb logcat -d -s RadioCall | grep "taken back"`: expect nothing. The phone's rules never hear a turn away.
7. Put Burooj's print back: `adb shell run-as dev.burooj.cockpitradio cp no_backup/own_voice/voice-print.json.keep no_backup/own_voice/voice-print.json`, then `adb shell am force-stop dev.burooj.cockpitradio`. Open the Feel page and check that it still says he is enrolled.

## Recipe 2: turning to someone in the room, chain on (`proof: human`)

Needs the judge chain on, which bills each judged line, so it needs Burooj's yes (`docs/dev.md`, "Switching bots by name").

1. Enrolled, chain on. Start a hands-free call with Otto, ask him something, and let him answer.
2. Turn to someone in the room and say one sentence to them ("can you grab the door?").
3. Expect: Otto's answer to it is never spoken; the line appears on the call screen for up to about 2.5 s, then leaves it; the screen says "Say a bot's name to talk again"; `adb logcat -d -s RadioCall | grep "taken back"` shows one line. Today Otto's conversation still holds the line and his answer (the shortcut above).
4. Say "Otto, are you there?": the gate opens and Otto answers.
