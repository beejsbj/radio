# T-273: a Radio call is a real call to Android

T-273 requires a Radio call to behave like an Android phone or VoIP call. When the user leaves Radio, the call should stay active with a status-bar chip and a Hang up action. The status-bar chip remains unverified on the phone. The decision and its sources are in `docs/research/2026-12-14-real-call-mode.md`: the call is made a call by Radio itself now, and registering it with Telecom (`core-telecom`) is a follow-up.

## What changed

- `calling/CallNotification.kt`: Android's ongoing-call notification, `NotificationCompat.CallStyle.forOngoingCall`, with the bot as the other end of the call (name, and face from `BotFaces`: its cached picture or its initial), Hang up (the service's `ACTION_END`), a timer from the call's start, and promotion requested (`setRequestPromotedOngoing`), which is what puts the call's chip in the status bar. Silent, not colorized. "On hold: phone call" while a phone call has the audio. A tap opens the call screen, as before.
- `CallService` goes foreground with type `phoneCall` as well as microphone and media playback (manifest: `FOREGROUND_SERVICE_PHONE_CALL`, `MANAGE_OWN_CALLS`, `POST_PROMOTED_NOTIFICATIONS`, `MODIFY_AUDIO_SETTINGS`; all install-time). If Android refuses a set of types it tries fewer, ending at media playback alone, as before.
- `calling/CallAudio.kt`: for the length of the call, `MODE_IN_COMMUNICATION` and `setCommunicationDevice`: a Bluetooth headset first, then wired or USB, then a hearing aid, else the loudspeaker (Radio's calls are hands-free). A headset connected or gone mid-call moves the call. A phone call (mode ringtone, in call, screening) holds the Radio call; when it ends or is turned down, Radio takes the mode and route back. At the end the route is cleared and the mode goes back to normal, unless a phone call has it.
- A call's replies play as `USAGE_VOICE_COMMUNICATION`, so they follow that route and the call volume (`VoiceFront` takes a `playback` parameter; voice messages and voice replies stay media). The microphone was already the voice-communication source with echo cancelling and noise suppression on.
- `calling/CallButtons.kt`: a media session while the call is open; a headset's hook button, or play-pause, hangs up.
- `CallRuntime.resumeAfterHold`: after a phone call, a hands-free call listens again.

## Criteria

1. **Leaving Radio shows Android's ongoing-call notification**: `CallNotificationTest` checks the call style (`EXTRA_TEMPLATE` CallStyle, call type ongoing), the bot as the call's person with a face, the title, category call, ongoing, Hang up sending `ACTION_END` to the call service, the tap opening `MainActivity`, promotion asked for, the timer, the held text, and that the service shows it from the start as a `phoneCall` foreground service. Red on stubs, green now. Screenshots, drawn by Android's own call-style templates in Robolectric (API 34, AOSP's look, not One UI's): `ongoing-collapsed.png`, `ongoing-expanded.png`, `on-hold-expanded.png`. Robolectric artifacts in them: the timer reads negative (Robolectric's clock), and the Hang up pill has no label. On the phone: `not run: needs Burooj` (recipe below).
2. **Communication mode, routed, restored**: `CallAudioTest` with a fake `AudioManager`: communication mode on the loudspeaker; Bluetooth before wired; a headset connected and gone mid-call; everything given back at the end; stopping twice. AEC: the existing voice-communication capture with `AcousticEchoCanceler` (unchanged); in communication mode the platform's call processing applies too. On the phone: `not run: needs Burooj`.
3. **A phone call arriving**: `CallAudioTest` simulates Telephony's mode changes: ringing then answered holds once, its end takes the audio back; a ringing call turned down resumes; Radio's own mode change is not a hold; a headset connected during the phone call waits; ending during a phone call leaves its mode alone. `CallHoldTest`: hands-free listens again after; push-to-talk waits for a press; no press if the microphone is somehow open (it would send the turn). The notification says "On hold: phone call" meanwhile. On the phone: `not run: needs Burooj`.
4. **Headset buttons**: `CallButtonsTest` sends media-button intents to the session's callback: the hook button hangs up once per press (down, repeat and up); play-pause hangs up; other keys are left alone; nothing after the call. On the phone: `not run: needs Burooj`.
5. **Nothing regresses**: the full Mac lane and `assembleDebug` on the final commit (results below). `CallServiceTest`'s title assertion now expects "Otto", the call notification's title, instead of "Call with Otto"; nothing else in it changed.

## Results

- Mac lane, `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`: app 606, call 161, speech 17; 0 failures, 0 skipped (`tests-final.txt`). `assembleDebug`, run on its own: BUILD SUCCESSFUL (`assemble-debug.txt`). Both ran on `de9d1a2`, after merging main (T-267, T-275). The later commits change docs only.

## On the phone (`proof: human`)

Install the PR's APK, then:

1. Start a call with Otto, wait for it to be ready, press Home. Expect: the status bar shows a call chip with a running timer; pull the shade and see Otto's face and name, "Ongoing call", and a red Hang up. Tap the notification: the call screen opens. Tap Hang up: the call ends and the notification goes. Also from the lock screen.
2. During a call with no headset, the reply comes from the loudspeaker, and the volume keys show the call volume slider. Connect Bluetooth earbuds mid-call: the next reply plays in them, and Burooj's voice is heard through their microphone. Disconnect them: back to the loudspeaker. After the call, play music: it plays normally (media volume, A2DP quality on the earbuds).
3. Echo: on the loudspeaker, let Otto give a long reply and stay silent. Expect no turn sent from his own reply (the transcript shows nothing of Burooj's).
4. Have someone ring the phone during a Radio call. Expect: Radio's reply stops, the notification says "On hold: phone call". Answer, talk, hang up: the Radio call is back, listening (hands-free). Again, turning the ringing call down: the same.
5. With wired headphones that have a button (or earbuds whose tap sends play-pause), press it once during a call: the call ends.
6. Locked-screen call (T-211, T-241): lock the phone mid-call; the call keeps going, replies play, and the chip shows on the lock screen's status bar.
7. Where Samsung puts Radio during a locked call (T-231's question; see the research note's last section). Do this on main's APK first, then on this PR's. Start a call, lock the phone, and while a reply plays run:
   ```
   pid=$(adb shell pidof dev.burooj.cockpitradio)
   for i in 1 2 3 4 5; do adb shell "cat /proc/$pid/cgroup; grep Cpus_allowed_list /proc/$pid/status; dumpsys activity processes dev.burooj.cockpitradio | grep -E 'curProcState|curSchedGroup|setAdj'"; sleep 3; done
   ```
   Then save each run under `docs/proof/T-231/`. Before this PR, T-212 saw `cpuset:/moderate`, `cpu:/background` and `0-2`. If this PR shows `foreground` or wider cores, the phone-call service or call mode is what moved it. If nothing changes, Telecom (T-277) is the next thing to measure.

## Not done, and what to know

- A Bluetooth headset's call button over its call channel (HFP), the car's display, a watch, and Android's own "hold and answer" choice when a phone call rings all need the call registered with Telecom. Follow-up ticket; the research note lists the criteria.
- Replies are now heard at the call volume, and on Bluetooth they go over the call channel (narrower sound than media), as a phone call's do. To undo just that, pass `VoiceFront.PLAYBACK` instead of `CallAudio.PLAYBACK` in `CallRuntime`.
- The service's wiring is under test since round 2 (`CallServiceCallAudioTest`), through a call that is still looking up its voice, with the audio swapped for a fake. The one line not under test is `begin` passing `whenEnded { runtime.endedCall }` to the runtime: a real `CallRuntime` needs a backend and the speech models.
- The notification's face is read once per bot, at a sample size near 128 px. Its colour is the default one, because the service doesn't hold the bot list.
- After #48 (T-253) lands, the name-following there posts this notification again, so the face follows the bot too (the face comes from the running call's bot id).

## Round 2 (PR #55 reviews: Sonnet 6334334281, Opus stand-in 6334778371)

- **The face on the first notification** (Opus 1): the bot id and start time are now set before the service's first `startForeground`. `CallNotificationTest`'s service test asserts the person's icon, and it went red on the unfixed code (`round2/red-before-fix.txt`).
- **The service gives the audio back on every stop** (Sonnet 1, Opus 5): the call's audio and headset button are claimed when a start is accepted, before the voice lookup. So a call that is still starting is a call to Android, and End, the service destroyed and a failed start all give them back. The runtime's end goes through `whenEnded`, then `callEnded` on the main thread, which gives the audio back before it takes the notification down. `CallServiceCallAudioTest` drives each of these through the service with `FakeCallAudio` (seam `CallService.callAudioDevices`) and checks a phone call's hold and resume (seam `CallService.afterPhoneCall`). Mutations: `round2/mutations.txt`.
- **A failed setup doesn't leak communication mode** (Sonnet 2): `CallAudio.start` undoes its claim and rethrows; the service carries on without call audio.
- **Radio's own mode request is always withdrawn** (Sonnet 3, Opus 3): `FakeCallAudio` now keeps Radio's request apart from a phone call's, as AudioService does.
- **Late mode and device events do nothing after the call stops** (Sonnet 4, Opus 2), at both the `CallAudio` and the service level.
- `CallButtons` uses `IntentCompat` (minSdk 31). `BotFaces` decodes with `inSampleSize` (`BotFaceSampleTest`). `CallNotificationTest` restores `voiceLookup`.
- Not changed: play-pause still hangs up (decision 3, left to Burooj after the phone run). Another VoIP app taking the mode is noted on T-277.
- **Merged with #48 (T-253) and the PR #48 re-check:** the conflicts were in `stopNow` and `begin`, and both sides are kept. The call's end now goes through `callEnded` on the main thread: it gives the audio back, then ends this call's own follower (a local in `begin`, not the service field), and removes the notification after that. `NotificationFollow` builds the notification outside its lock and locks only the post. A hold now posts again through the follower's `repost()`, so it can't post after the call's end has closed the follower (`NotificationFollowRepostTest`; with the follower's open check removed, it goes red: `round2/mutation-repost.txt`). `NotificationFollowTest` is unchanged.
- **Round 2 proof at `3eb6229a`:** the full Mac lane passed with app 673, call 161 and speech 17 tests, 0 failures (`round2/tests-final.txt`). The new tests went red on the unfixed code (`round2/red-before-fix.txt`). All nine mutations went red (`round2/mutations.txt`, `round2/mutation-repost.txt`). `assembleDebug` was not run again this round.
