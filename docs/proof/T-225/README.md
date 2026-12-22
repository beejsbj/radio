# T-225: live mode, proofs

Branch `feat/live-voice-mode`. Everything that doesn't need the provider's credit is built and tested here; the device proofs below **need the $10 of prepaid OpenAI credit**, which has not been bought, so they are **not run**. No paid call was made while building this: every test runs against a scripted provider.

## What streaming proves

Burooj chose to keep natural streaming on December 18. A live voice can make a false claim before its transcript arrives, and its audio and transcript can disagree. Neither can start a job, approve one or establish its outcome. The phone separately plays two rising notes and a local reading for a verified hand-off result. See [the T-226 controls](../T-226/README.md#conversation-and-the-two-rising-notes) for the false claim, conflicting audio and transcript, missing evidence and recovery. The device and delivery checks below remain open.

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| The plugin mints a short-lived credential; the phone holds no provider key | `plugin/cockpit/tests/test_live.py`: `test_only_a_short_lived_credential_reaches_the_phone`, `test_the_app_holds_no_openai_key` (scans `app/`) | passed |
| A read-only bot summary, with no write route | `test_live.py`: `test_the_bot_summary_is_read_only`, `test_a_long_memory_is_capped`; `test_live_hermes.py`: `test_the_bot_summary_reads_the_profiles_memory`, `test_the_bot_summary_of_an_unknown_bot_is_refused` | passed |
| Radio's transcript is its own conversation in the plugin's log, never a bot's history or session, and starts no run (revised 2026-12-15: Burooj, "Its the *app*") | `test_live.py`: `test_radio_keeps_its_own_conversation_and_no_bot_gets_it` (idempotent; read back from the log), `test_a_bad_transcript_is_refused`, `test_a_bot_called_radio_would_share_its_key_so_the_transcript_is_refused`; `test_live_hermes.py`: `test_the_adapter_has_no_way_into_a_bots_session_for_a_live_call` | passed |
| The live voice is Radio, from the bots' summaries (the call's bot at least); name and set are one setting | `test_live.py`: `test_the_live_voice_is_radio_and_knows_the_calls_bot` (no "Hermes" in the prompt), `test_the_name_and_the_bots_it_knows_are_one_setting` | passed |
| Live turns go through the gate first, including the judge's "to whom" | `LiveModeTimelineTest`: `live turns take the gate's judge step, from admitted stretches only` (red before the fix: the judge was never asked) | passed |
| Fallback to direct mode between turns, with the cue | `LiveModeTimelineTest`: refusal mid-sentence, a refused turn goes to the bot, a silent live voice, credit running out mid-speech, refused as the call starts (red first for the first four) | passed |
| The app's live session: credential only, one reply at a time, refusals mapped, nothing said in the logs | `LiveSessionTest` (MockWebServer WebSocket), `LiveProtocolTest`, `HermesBackendLiveTest` | passed |
| (round 2) The engine hears each reply in order (start, words, stop), whichever frame comes first; a player failure ends live mode, not the call | `LiveSessionTest`: `the engine hears a reply in order, whichever frame comes first` (sends the words before the audio: the flake made certain), `a player that fails ends live mode instead of the call` (both red first) | passed |
| (round 2) A fallback loses no turn; a reply cut short releases its turn; trailing audio after the switch is ignored; the 8 s clock starts when the live voice is free | `LiveModeTimelineTest`: `a fallback with turns pending loses none of them`, `a reply that ends without its words releases its turn`, `audio that comes after the switch to direct mode is not the call speaking`, `the reply clock starts when the live voice is free…` (all red first) | passed |
| (round 2) Direct and a dry run never ask for a credential; the wait is 4 s and is enforced; End during it is kept | `LiveStartTest` (switch-off: letting Direct ask fails `Direct never asks for a credential`); `HermesBackendLiveTest`: `giving up on a credential closes its request…` (red first: 5,319 ms) | passed |
| (round 2) A credential opens sessions for 60 s; at most 4 mints a minute a device | `test_live.py`: `test_only_a_short_lived_credential_reaches_the_phone`, `test_minting_is_limited_per_device` (switch-off: with the limit skipped, it fails) | passed |
| (round 2) Until T-226 the live voice says nothing reaches the bot | `test_live.py`: `test_the_live_voice_is_radio_and_knows_the_calls_bot` | passed |
| The Feel page's mode switch, direct by default | `FeelScreenTest`: `live mode is off until chosen, and the choice is kept`, and the round-trip of every switch | passed |
| "Hey Radio", small talk, time to first audio, transcript in Radio's conversation, live mode lost mid-call | Device recipe below, steps 2 to 5 | not run: needs the $10 of credit, then the device runner |
| Auto with no key starts direct quietly; Live with no credential says so at once | Device recipe below, steps 6 and 7 | not run: no spend needed, but needs the phone |
| Cues re-recorded in a live-voice preset | none | left: the persona is undecided (noted on T-225) |

## Device recipe

Steps 1 to 5 **need the $10**: only after the separate OpenAI project holds it (`docs/dev.md`, "Before going live") and the plugin is deployed with `extra.live` set. Steps 6 and 7 **need no spend**: they run with no key at all. Synthetic speech only (`smoke-v18`'s method); nothing of a real conversation is committed: keep the logs on bjslab and commit only counts and times.

1. **Set up.** Feel page → Mode → **Live**. Start a call with Otto from the app.
2. **"Hey Radio" and small talk.** Play the synthetic line "Hey Radio, how's it going?", then "Otto, what a slow morning." Expect: the call screen shows the live picture and the live voice's name; the live voice answers each aloud; `adb logcat -s RadioCall RadioTurnTiming` shows `live: session open`, `turn-end ... live=true` and `live: turn sent chars=N`, never the words.
3. **Time to first audio.** From the same log, `turn-timing ... firstAudioMs=` for each live turn. Record the median and the worst; the target is under 1.5 s.
4. **Transcript in Radio's conversation.** On bjslab, count Radio's rows before and after: `sqlite3 ~/.hermes/plugin-data/cockpit/history.db "select count(*) from messages where bot='radio'"` (a number, never text). Two more per exchange (`voice_turn` and `live_voice`). `plugin/proof/history-count.sh otto` is unchanged (no bot's history gets them), and the gateway's log shows no turn for those minutes.
5. **Live mode lost mid-call.** While the live voice is speaking a long answer, cut its session: turn on airplane mode for a few seconds, or let the credit run out. Revoking the key is no test: a session already open goes on after its credential lapses or its key is revoked. Expect: the sentence finishes, then the "switching to direct mode" cue; the next turn ("Otto, what time is it?") is answered by Otto in Otto's own voice; the log shows `live: refused reason=...`.
6. **Auto with no key (no spend).** Feel page → Mode → **Auto**, with no live key on the plugin: the call starts in direct mode with no cue, within 4 s.
7. **Live with no key (no spend).** Feel page → Mode → **Live**, with no live key: the call starts, says at once that live mode isn't available, plays "switching to direct mode", and Otto answers the next turn.

Record the results here as counts and times only.
