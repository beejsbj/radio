# T-220 proof: starting and ending calls

Every result below is for the PR's final commit unless it says otherwise. Nothing was run on the phone (off Wi-Fi, no ADB, tonight's rule).

## Criteria

| # | Criterion | Proof | Result |
|---|---|---|---|
| 1 | Each wake phrase reaches the right bot | `WakeListeningTest` (routing, and a timeline: headset on, "hey Rose", Rose gets the turn) and `WakeBundleTest` (reads the real `wake-phrases.json`: all four Hermes phrases reach `hermes`, every spec bot answers to "hey <name>") | passed |
| 2 | 10 minutes with nothing said to a bot ends the call | `StartEndCallsTimelineTest` (a silent call; a phone call that holds the call does not use the ten minutes, even when a reply ends during the hold; after a turn; turns every 5 min keep it open; a bot working 11 min keeps it open, the quiet counts from its reply) | passed |
| 3 | "Bye" ends the call | `StartEndCallsTimelineTest` and `OwnVoiceGateTimelineTest` (hands-free, push-to-talk, with a voice enrolled the own-voice gate decides first and with none enrolled it ends at once, a farewell held for the gate is never sent as a turn, farewell variants, asks that merely contain "bye" don't end it, a bye behind a turn for another bot sends that turn first) | passed |
| 4 | The end button ends the call | `StartEndCallsTimelineTest` (already T-211's rule; asserted again) | passed |
| 5 | No headset + default setting: the mic is not captured at all | `WakeListeningTest`: the policy says no for every combination of the other inputs; a `WakeListener` driven through a day of events never calls `openCapture`; `MicCaptureSitesTest`: only `VoiceFront` and `MicCapture` create an `AudioRecord`, only `WakeService` opens a `MicCapture`; `WakeListeningTest` and `QuickStartBlockedTest`/`WakeServiceTest`: no listening while the Quick start notification is blocked, found at once from Android's block broadcast and at every refresh | passed. On the phone: `not run: no ADB (phone off Wi-Fi)` (recipe A) |
| 6 | Radio qualifies for the assistant role; the manifest declares each entry point | `StartEntryPointsTest` under Robolectric, from the real manifest: ASSIST and VOICE_COMMAND resolve to `StartCallActivity` (exported, out of recents), the tile service needs `BIND_QUICK_SETTINGS_TILE`, `WakeService` is a non-exported microphone service; the role is read with `RoleManager` | passed. Role holder on the phone: `not run: no ADB (phone off Wi-Fi)` (recipe B); the side key: `not run: needs Burooj` |
| 7 | The tile and the lock-screen action start a call | Unit: the assist activity (side key, headset and car buttons), the tile's own `TileStartActivity` (not exported) and the notification action each send `CallService` `ACTION_START` for Otto, with their source (`StartEntryPointsTest`); while wake listening runs, the notification's delete intent puts it back when swiped away, and with nothing listening the swipe stands (`WakeServiceTest`). On the phone, with screenshots: `not run: no ADB (phone off Wi-Fi)` (recipe C) | unit passed; device not run |
| 8 | The updater's call hold sees a call that is still starting | `CallsActiveTest`, and `UpdaterTest` "a call still starting from a wake phrase, the side key or the tile holds the install too" | passed |
| 9 | The Feel page has the wake switch and the assistant button | `FeelWakeTest` (default, kept across a restart, tap, button; the text says the phone listens while locked and why a block stops it) | passed |
| 10 | Wake listening follows the headset on the phone | `not run: no ADB (phone off Wi-Fi)` (recipe A) | not run |
| 11 | False wakes counted over an hour of talk with a headset | `not run: no ADB (phone off Wi-Fi)` (recipe D) | not run |

## Test counts (round 5, head of the PR; Mac lane)

`:call:test` 287 run, 0 failed. The full `:app:testDebugUnitTest` 1091 run, 0 failed. CI runs the same suites.

## What covers each behaviour

Named tests, not counts: a count goes stale when a test is added, a name does not. "Covered by" means the tests exercise the behaviour; it is not a claim that turning the behaviour off turns each of them red. The two switch-off results recorded here (`Calls.active` and the blocked-notification check) were run, and say so.

| Behaviour | Covered by |
|---|---|
| `WithHeadset` listens only with a headset or the car (`ListeningPolicy`) | `WakeListeningTest`: "with no headset and the default setting the policy never listens, whatever else is true", "with a headset connected the default setting listens", "always on listens with no headset, off never does", "a listener never opens the microphone with no headset and the default setting, across a day of changes", "the microphone opens when a headset connects and closes when it goes" |
| `WakeListener` opens the capture only when the policy says so | `WakeListeningTest`: "a listener never opens the microphone…", "always on listens with no headset, and switching it back to the default shuts the microphone", "a wake phrase closes the microphone for the call and the listener stays shut until the call is over", "a hit that arrives after the microphone closed starts nothing", "a capture is closed without the listener's lock held" |
| No listening while the Quick start notification is blocked | `WakeListeningTest`: "nothing listens while its notification cannot be shown, whatever the setting", "a listener closes its capture when the notification is blocked, and opens it again when it is back"; `QuickStartBlockedTest`; `WakeServiceTest`: "the Quick start channel blocked while the service runs stops it at once", "the app's notifications blocked while the service runs stops it at once", "a block found by the next refresh stops the service" |
| The idle end (ten minutes with nothing said to a bot) | `StartEndCallsTimelineTest`: "a call nobody says anything in ends after ten minutes", "ten minutes after the last thing said to a bot the call ends, not before", "a turn every few minutes keeps the call open", "a bot still working keeps the call open past ten minutes, and the quiet counts from its reply", "a turn begun at 595 seconds reaches the bot, and the call stays open until its reply plus ten minutes", "a push-to-talk turn held down across ten minutes is not cut off", "a turn whose end is only found by a tick at ten minutes is sent first, not dropped"; and, for a phone-call hold, "a fifteen-minute phone call that holds the call does not end it, and the quiet counts only live time", "a reply that finishes during a phone call leaves exactly ten minutes of live quiet after the call", "a call held at the ten-minute mark stays open" |
| "Bye" ends the call, and is never sent to the bot | `StartEndCallsTimelineTest`: "bye ends a hands-free call, and is not sent to the bot", "bye ends a push-to-talk call too", "thanks, goodbye and similar farewells end the call", "a bye held behind a turn for another bot still ends the call and sends the turn first"; "bye said inside an ask does not end the call" is the negative case (it passes with "bye" off, by design). With a voice enrolled, `OwnVoiceGateTimelineTest`: "a farewell the gate turns away does not end the call", "a farewell the gate lets through ends the call, and is not sent to the bot", "a farewell held behind a turn is not sent to the bot if the gate goes before it is asked", "with no voice enrolled a farewell ends the call at once, as before" |
| The End button ends the call | `StartEndCallsTimelineTest`: "the end button ends the call whatever else is going on" |
| `Calls.active` counts a call that is still starting | see `mutation-calls-active.txt` (a recorded switch-off run) |
| The blocked-notification check in `WakeService.refresh` | **Switch-off run (round 4):** with the check removed, 3 tests in `WakeServiceTest` went red (the channel broadcast, the app broadcast, the next refresh); restored with `git checkout` |

The idle-end and "bye" tests were written before the behaviour (they failed first: `EndReason.Bye` didn't exist, then each idle and bye test failed on behaviour). The policy and listener were written with their tests, so for those the tests above are the evidence.

## The keyword bundle

`app/models/kws/build-bundle.sh` rebuilt the bundle off the phone in 4 s: it downloaded the pinned sherpa-onnx model, checked its SHA-256 (`f170013b…561a`), wrote `keywords.json` with the 3 command phrases and 13 wake phrases (`bundle-keywords.json`, with the BPE pieces and token ids), and `check_bundle.py` passed ("encoder/decoder/joiner match the soniqo-kws-onnx-v1 layout"). The bundle itself is not committed (it is pushed to the phone, `docs/dev.md`). No phrase pair shares a token sequence.

**An offline hearing check** (`offline-wake-check.py`; sherpa-onnx's own decoder on the same model, not soniqo's native spotter, and macOS text-to-speech voices, not Burooj): 92 clips, 4 voices. At the threshold the app uses (0.3), 25 of 52 spoken wake phrases were heard (a phrase counts only if it is the right one); 0 of 40 sentences of ordinary talk woke anything. Thresholds 0.2 to 0.5 gave 22 down to 16 and 24, so 0.3 sits at the top of what was tried. Read it as: the phrases are heard but not reliably by synthetic voices, and Burooj's voice, and soniqo's decoder, may do better or worse. Short phrases ("hey cpr", "hey cook", "hey klaw") were missed most. This is the open risk, and recipe D is what will settle it.

## Recipes for the device criteria (when the phone is on Wi-Fi again)

Hold `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock` for every phone step. Push the rebuilt bundle first:

```sh
app/models/kws/build-bundle.sh /tmp/radio-kws
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/push-private-files.sh /tmp/radio-kws models_kws
```

**A. No capture without a headset; capture with one.** Open Radio once (so the wake service starts), leave the Feel switch at its default, disconnect every headset and Bluetooth device.
```sh
adb logcat -c
# an hour, or at least 5 minutes, of normal use with no headset
adb shell "dumpsys audio | grep -A3 -i recording | grep -c dev.burooj.cockpitradio"  # 0: Radio is not capturing (a count only, counted on the phone: no other app's recording leaves it, T-347)
adb logcat -d -s RadioWake                                    # Radio's own log: no "wake-listening" line
```
Then connect a Bluetooth headset: the same count is above 0, Android's microphone indicator is on, and `adb logcat -d -s RadioWake` is quiet (counts only). Disconnect it: the recording entry goes and `wake-listening-stopped listenedS=… wakes=…` is logged. Repeat with the switch on Always on (records with no headset) and Off (never).

**B. The assistant role.** On the Feel page tap "Make Radio the default assistant", pick Radio. Then:
```sh
adb shell cmd role get-role-holders android.app.role.ASSISTANT   # lists dev.burooj.cockpitradio
```
`proof: human`: a long press of the side key (and a headset's button) starts a call; `adb logcat -d -s RadioCallService | grep "call requested from"` says "the assistant key".

**C. The tile and the lock-screen button.** `proof: human` for the taps: the tile and the button sit under the shade and on the lock screen, which show Burooj's other notifications, so the runner never opens or screenshots them (corrected by T-293). Burooj adds the "Radio call" tile and taps it with Radio closed; then, locked, taps "Start call" on the Cockpit Radio notification and unlocks. The runner checks only Radio's log: `adb logcat -d -s RadioCallService | grep -c "call requested from the tile"` and `… "call requested from the notification button"`, each 1.

**D. False wakes.** Headset connected, an hour of normal talk (driving, calls, music, a podcast), Radio in the background:
```sh
adb logcat -d -s RadioWake | grep -c "wake-hit"          # hits
adb logcat -d -s RadioWake | grep "wake-listening-stopped" # listenedS and wakes
```
A hit Burooj didn't mean is a false wake; the call it opened ends by itself after 10 minutes, or by his End. Post the count per hour on T-220. If it is high, raise `WakeSpotter.THRESHOLD`; if the phrases are missed, lower it, and rebuild.
