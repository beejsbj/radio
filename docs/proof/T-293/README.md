# T-293: wake listening follow-ups to T-220 (PR #8)

The rule these protect: **wake never listens without its notification.** Gaps 1 to 5 of the ticket landed inside PR #8 (rounds 4 and 5). This folder covers what was left, in two PRs:

- **Part 1:** Haiku's round-5 blocker, CodeRabbit's eight threads on #8, and Opus's test-quality items (a) to (d).
- **Part 2:** forgotten calls (gap 6), the spoken-approval guard (gap 7), and the small leftovers (e), (f) and (h).

## Part 1: criteria

Every test below was red for the stated reason before its fix, on the Mac lane (`radio-mac-gradle`). Where the fix came first, a mutation shows the test turns red without it.

| # | Criterion | Proof | Red first |
|---|---|---|---|
| 1 | The same `WakeService` started again before `onDestroy()` (Off, then Always) is the running one: a swipe brings its notification back | `WakeServiceTest`: "switched Off then Always again before the service is gone, a swipe brings the notification back" | `expected:<Listening for wake phrases> but was:<null>` |
| g | Between `stop()` and `onDestroy()` nothing reopens the microphone | `WakeServiceTest`: "a change that comes after the service stopped itself opens no microphone" | `nothing opened without a start expected:<1> but was:<2>` |
| c | Android refusing the microphone is retried, and the notification says "Paused" | `WakeServiceTest`: "a microphone Android refuses is tried again, and the notification says it is paused" | `expected:<[Paused: microphone unavailable]> but was:<[Ready]>` |
| d | A late failure from a replaced capture doesn't close the healthy one | `WakeServiceTest`: "a late failure from an old capture leaves the new one open"; `WakeListeningTest`: "a stop report says whether it was the open capture's" | `the new capture is still open` |
| e | A hit from a replaced capture starts no call | `WakeListeningTest`: "a hit from a capture already replaced starts nothing, and the new capture stays open" | mutation: with the `capture !== from` check removed, red |
| f | A tick that ends the call on "bye" reports nothing after the end | `StartEndCallsTimelineTest`: "a bye found by a tick ends the call, and nothing is reported after the end" | NoAnswer, its timing and a cue at 32000 ms after EndCall |
| g' | "bye Dr. Rose" is a goodbye | `StartEndCallsTimelineTest`: "bye to a bot whose name has punctuation ends the call" | `isGoodbye` false |
| a' | The tile is labelled "Radio call", lit or not | `StartEntryPointsTest`: "the tile is labelled Radio call whether a call is open or not" | `expected:<Radio[ call]> but was:<Radio[]>` |
| b' | The Feel page asks for the microphone only from the wake-phrase control | `WakeStarterTest` (3 cases) | "another Feel edit while wake phrases are on asks for nothing" red |
| h' | After a bundle push, the wake service is restarted | `docs/dev.md`, "The wake phrases in the keyword bundle" | docs only |
| (a) | The block-receiver tests depend on the receiver | `WakeServiceTest` waits for the bundle's load before blocking; with the receiver's `onReceive` emptied, both receiver tests went red | mutation, recorded here |
| (b) | The delete intent is the swipe broadcast; the hold at start is told after `start()` | `WakeServiceTest`: "the notification's delete intent is the swipe broadcast…"; `CallServiceCallAudioTest`: "a phone call that came while the call was still starting…" | hold: with `holdBegan()` moved before `startRuntime`, red |
| (c) | The wake setting doesn't leak out of `WakeServiceTest` | already reset in its `@After` (PR #8 round 5); checked, unchanged | — |
| (d) | The KDoc Opus named sits on its declaration | checked: it does. Two other misplaced KDocs in `CallRuntime.kt` are moved | — |

(Letters with a prime are CodeRabbit's a, b, g, h, told apart from Opus's (a) to (h).)

## Device recipes (not run: device run after 2 am by the device runner)

Hold `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock` for every phone step. Never read the shade's content; the checks below read only Radio's own notification id (22) and Android's recording list. Screenshots stay on bjslab (T-274): commit only the outcomes.

```sh
radio_notification() { adb shell dumpsys notification | grep -c "pkg=dev.burooj.cockpitradio.*id=22"; }  # 1: posted, 0: gone
radio_recording()    { adb shell dumpsys audio | grep -A3 -i "recording" | grep -c dev.burooj.cockpitradio; } # >0: the mic is open
```

**1. Blocked mid-session (the ticket's own recipe; the fix landed in #8).** Feel → Wake phrases → Always on. Open Radio once. `radio_recording` > 0. Long-press the notification, turn off "Quick start". Within 2 s: `radio_recording` is 0 and Android's microphone indicator is gone.

**2. Off, then on again at once, then a swipe (item 1).** Allow "Quick start" again. Feel → Wake phrases → Off, then Always on within a second. `radio_recording` > 0. Pull the shade and swipe the Cockpit Radio notification away (by hand, or `adb shell input swipe` across its row, found from a screenshot kept on bjslab). Within 1 s: `radio_notification` is 1 again and it reads "Listening for wake phrases".

**3. The tile's name (a').** Open the tile editor: the tile reads "Radio call". Tap it to start a call: lit, it still reads "Radio call". End the call.

**4. The microphone asked for only from the wake control (b').** `adb shell pm revoke dev.burooj.cockpitradio android.permission.RECORD_AUDIO`. Feel page with Wake phrases on "With a headset or the car": pick Push-to-talk. No permission dialog (`adb shell dumpsys window | grep -c permissioncontroller` is 0). Change Wake phrases to Always on: the dialog appears. Grant it.

**5. A bundle push is heard (h').** Push the bundle as `docs/dev.md` says, with its restart line. `adb logcat -d -s RadioWake | grep -c "wake phrases off"` is 0 after the restart.

## Part 2: criteria

| # | Criterion | Proof | Result |
|---|---|---|---|
| 6 | Talk the own-voice gate turns away doesn't keep a forgotten call open | `StartEndCallsTimelineTest`: "talk the own-voice gate turns away does not keep a forgotten call open" | red (the call never ended), then green |
| 6 | A push-to-talk turn talked for over ten minutes is sent, and the call stays open (round 2, Opus's probe) | "a push-to-talk turn talked for over ten minutes is sent, and the call stays open" | red on a1598d0 (the call ended at 601 s, nothing sent), then green |
| 6 | Talk left on ends the call 30 minutes after the press | "a push-to-talk call left with Talk on ends thirty minutes after the press" | red on a1598d0 (ended at 601 s), then green |
| 6 | A phone call's hold doesn't count toward Talk-on's 30 minutes | "Talk left on across a phone call is not cut off when the phone call ends, and the whole turn is sent"; "Talk left on and forgotten across a phone call ends after thirty minutes of live time" | both red on c4579fe (ended at 1860 s, as the phone call ended), then green; shifting `windowOpenedAt` in place of the new clock drops "pick up milk" |
| 6 | His own voice keeps the call open, even a line not for a bot (round 2) | "his own that felt off at 595 seconds keeps the call open" | red on a1598d0 (ended at 600 s), then green |
| 6 | A turn waiting for the judge holds the end off (round 2, Sonnet) | "a turn waiting for the judge at ten minutes is sent, not cut off" | red with `held.isNotEmpty()` removed (mutation), then green |
| 6 | A hold that never ends ends the call after two hours | "a phone call that never gives the audio back ends the call after two hours" | red, then green |
| 6 | Burooj's own turn at the ten-minute mark, with the room talking, still reaches the bot | "with the room talking, Burooj's own turn at 595 seconds still reaches the bot and keeps the call" | guard: green before and after |
| 7 | A call started from a locked phone can't approve by voice | `shortcut:` on `CallAction.AnswerApproval`. No rule emits it yet, so a test would prove nothing; the note is on T-249 and T-218 | marker, not a guard |
| h | After a stop for another reason a swipe stands, and opening Radio brings the button back | `WakeServiceTest`: "after a stop for another reason a swipe stands, and opening Radio brings the button back" | pins today's behaviour (no red: nothing changed) |

The decisions on 6 and h are provisional and recorded on T-293.

**6. Snoozing (Opus (f); recipe only, not run: device run after 2 am by the device runner).** Turn on Settings → Notifications → Advanced → "Allow notification snoozing". Wake phrases → Always on, so `radio_recording` > 0. Swipe the Cockpit Radio notification partway and tap the snooze control for 15 min. Record two things on T-293: whether Android offers snooze for it at all (it is a foreground service's notification), and whether `radio_notification` goes to 0 while `radio_recording` stays above 0. If both, wake listens unseen for the snooze: the fix would be to stop listening on snooze (`NotificationListenerService` is not available to Radio), so file it as a follow-up.
