# Real call mode: what Android needs for a Radio call to be a call (T-273)

2026-12-14. Sources are Android's public docs, read on this date; no app's code was opened (ADR 0003).

## The question

Burooj: "When I call Duet or OpenBot, the phone knows it's in call mode. When I leave the app it shows that hanging notification with hang up… Really fit the parity." Today a Radio call is a foreground service of type microphone and media playback with a plain notification ("Call with Otto", End call), and replies play as media.

## What the docs say

**The notification.** `NotificationCompat.CallStyle.forOngoingCall(person, hangUpIntent)` makes the large-format call notification: "This notification will have a hang up action, will allow up to two custom actions, and will have a default content text for an ongoing call." The person "needs to have a non-empty name"; the style does not draw the large icon, so the face goes on the `Person`. ([CallStyle](https://developer.android.com/reference/androidx/core/app/NotificationCompat.CallStyle))

**The status-bar chip.** Android's Live Updates page lists CallStyle as eligible for promotion, which shows "as a chip in the status bar" and at the top of the shade and lock screen. Promotion is asked for, not automatic: the `POST_PROMOTED_NOTIFICATIONS` permission (install-time), `setRequestPromotedOngoing(true)`, an ongoing notification with a title, not colorized, on a channel above `IMPORTANCE_MIN`. Its listed uses include "ongoing phone calls". OEMs may add criteria. ([Live Updates](https://developer.android.com/develop/ui/views/notifications/live-update))

**The foreground-service type.** `phoneCall` needs `FOREGROUND_SERVICE_PHONE_CALL` and "at least one of: the app has declared the `MANAGE_OWN_CALLS` permission … or is the default dialer". `MANAGE_OWN_CALLS` is an install-time permission. The type is meant to "continue an ongoing call". `microphone` still needs `RECORD_AUDIO` and still cannot be created from the background. The docs don't say how `phoneCall` combines with `microphone`; we keep both, plus media playback. ([FGS types](https://developer.android.com/develop/background-work/services/fgs/service-types))

**Call audio.** `AudioManager.setMode(MODE_IN_COMMUNICATION)` declares "an audio/video chat or VoIP call is established"; `setCommunicationDevice` picks the output (speaker, earpiece, wired, Bluetooth), replacing `setSpeakerphoneOn` and `startBluetoothSco`, and lasts until `clearCommunicationDevice` or the device goes. Apps should clear both when the call ends. Only playback with a voice-communication usage follows the communication device, so a call's replies must play as `USAGE_VOICE_COMMUNICATION`, not media. ([AudioManager](https://developer.android.com/reference/android/media/AudioManager))

**A phone call arriving.** `TelephonyCallback.CallStateListener` needs `READ_PHONE_STATE`, a runtime permission. `AudioManager.OnModeChangedListener` needs none: ringing is `MODE_RINGTONE`, a phone call is `MODE_IN_CALL`, and the mode goes back when it ends. Radio's voice front already pauses on those two modes and on losing audio focus.

**Jetpack `core-telecom` (`CallsManager`).** It registers the call with Telecom, so Bluetooth headsets, Android Auto and watches can manage it ("Remote devices … are capable of call management without direct phone interaction"), a phone call arriving puts it on hold (`onSetCallInactive`), and routing goes through `availableEndpoints` and `requestEndpointChange`. It requires `MANAGE_OWN_CALLS`, the `phoneCall` type, a CallStyle notification within 5 seconds of `addCall`, an answer to every system request within 5 seconds, and says: "Don't use `setCommunicationDevice` … when using Telecom." 1.1.0 is stable; on SDK 34 and up it uses Telecom's transactional API. ([core-telecom](https://developer.android.com/develop/connectivity/telecom/voip-app/telecom))

## Decision

**Build the call ourselves now; put Telecom on its own ticket.**

This PR makes a Radio call a call in everything Android shows and plays, without Telecom:

- a `CallStyle` ongoing-call notification with the bot's name and face, Hang up, a running timer, and a request for promotion (the status-bar chip);
- a foreground service of type `phoneCall` as well as microphone and media playback;
- communication mode for the length of the call: replies play as voice communication, routed to a Bluetooth or wired headset when one is connected and to the loudspeaker otherwise (a hands-free call), with echo cancellation on the voice-communication microphone, and everything restored when the call ends;
- a phone call arriving puts the Radio call on hold ("On hold: phone call" in the notification), and when it ends the call is taken back and, hands-free, Radio listens again;
- a media session while the call is open, so a wired headset's hook button (and a headset's play/pause) hangs up.

Why not Telecom now:

- It takes routing away from the app (no `setCommunicationDevice`) and adds two 5-second deadlines to the call's start and every system request. Getting either wrong shows up only on the phone, and the phone is out of reach today, while Burooj wants to try this today.
- Robolectric on SDK 34 can't stand in for Telecom, so nothing in it could be proved red then green here.
- The app-owned path is what it would fall back to anyway when Telecom refuses a call.

What only Telecom gives, and so is still missing after this PR:

- A Bluetooth headset's call button over the hands-free profile (HFP) ends a Telecom call. Without Telecom it does nothing once the call's audio is on the headset's call channel, so the media-session hang-up covers wired headsets and buttons sent as media keys only.
- The car's display and a watch showing "Otto" as the call.
- The system's own call-waiting choice ("hold and answer") when a phone call rings.

Those are the follow-up ticket's acceptance criteria. That ticket would replace `CallAudio`'s routing with Telecom's endpoints, keep the notification as is, and fall back to this path when `addCall` fails.

**To reverse:** remove `phoneCall` from the manifest and `goForeground`, return `CallRuntime`'s playback to media, and drop `CallAudio` and `CallButtons` from `CallService`; the notification falls back to a plain one by removing the style.
