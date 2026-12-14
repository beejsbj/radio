# T-224: voice messages: proof

Every criterion, its proof, and what was run. Run on the final commit. Raw output sits beside this file.

| # | Criterion | Proof | Result |
|---|---|---|---|
| 1 | Messages queue while the bot is busy and are delivered in order; the reply comes back in the same form as the message | Store, outbox, ViewModel and plugin tests: `VoiceMessageStoreTest`, `RadioViewModelVoiceMessageTest`, `test_adapter_hermes.py::test_messages_that_wait_while_the_bot_is_busy_are_answered_each_in_its_own_form_and_in_order` | passed |
| 2 | A voice message to Rose while she's busy gets a reply that plays by itself on a headset; with no headset and the speaker off, a notification appears and plays when tapped | Policy tests (`ReplyDeliveryTest`, `PushHandlerVoiceTest`, `LiveReplyGateTest`, `LiveRepliesTest`); the device half is below | tests passed; device: **not run: no ADB (phone off Wi-Fi)** |
| 3 | A typed message's reply doesn't play by itself | `ReplyDeliveryTest`, `PushHandlerVoiceTest`, `VoiceMessageScreenTest`, plugin `test_the_reply_to_a_voice_message_is_pushed_marked_voice_and_a_typed_ones_is_not`; device half below | tests passed; device: **not run: no ADB (phone off Wi-Fi)** |
| 4 | A voice message reaches Hermes Agent as a transcript only | `test_adapter_hermes.py::test_a_voice_message_reaches_hermes_as_a_transcript_only_and_keeps_no_audio_or_words_in_logs` (Hermes-backed, on bjslab) | passed |

Run on the final code (merged with `origin/main` at 1872c55): `plugin-tests-bjslab.txt` (301 passed, with Hermes Agent), `plugin-tests-local.txt` (300 passed, 1 skipped: the Hermes-backed ones need bjslab), `final-gradle-tests.txt` (`:call:test`, `:speech:test`, `:app:testDebugUnitTest`). The later rounds' runs are in `round2/` to `round4/`; the `assembleDebug` logs of rounds 1 to 3 were trimmed, and `round4/assemble-debug.txt` is the last.

Red before green: see `red-green.md`.

## Device proofs (not run: no ADB, phone off Wi-Fi)

Needs the plugin from this branch live on bjslab first (merge agents deploy `main`), then the debug app from this branch. Rose must be a bot with a voice.

1. **Voice message while busy, headset.** Connect a headset. Ask Rose for something slow by typing ("count to 200 slowly, one number per line"). While she works, open her conversation, tap the mic, say "what is on today", tap the mic again. Expect: the message shows at once as a voice message, waiting; it goes out when she finishes the first; the answer shows as a voice reply and plays by itself in the headset, in Rose's voice.
2. **No headset, speaker off.** Unplug it. In Settings of the screen (⋮) leave "Speak voice replies on the phone's speaker" off. Send a voice message and press Home before the answer. Expect: a notification from Rose with the words; nothing plays; tapping it speaks the reply (a "Rose is speaking" notification shows while it does).
3. **Typed message.** With the headset connected, type a message and send. Expect: the reply shows and does not play by itself; it has no play button.
4. **Hold to talk / spoken trigger** (not a criterion, worth a look): hold the mic, speak, let go: it sends. Switch on "Listen for Hey Rose, message:" and say "Hey Rose, message: buy oat milk, send now": it sends. Say something else near the phone: nothing is kept.

After each, `adb shell dumpsys notification` must not be used (never read the notification shade). Check the screen only.

## Privacy checks (run on the final commit)

- **No audio file is written.** `grep -n "File(\|FileOutputStream\|createTemp\|openFileOutput\|writeText\|cacheDir\|filesDir"` over the new app files (`VoiceMessageRuntime.kt`, `ReplyPlayer.kt`, `ReplyPlaybackService.kt`, `VoiceMessageUi.kt`) finds nothing. The only microphone reader is `VoiceFront`, which keeps audio in memory (its class comment); the runtime only ever receives words.
- **No transcript in logs.** The only log lines in the new app files (`Log.`) are in `ReplyPlaybackService.kt`: "Playing a voice reply from <bot id>" and the exception class name when Android refuses a background start. The plugin test `test_a_voice_message_reaches_hermes_as_a_transcript_only_and_keeps_no_audio_or_words_in_logs` asserts the transcript is absent from captured logs.
- **The plugin receives text only.** Same test: the event is voice-typed, its text equals the transcript, no media, no upload files.
