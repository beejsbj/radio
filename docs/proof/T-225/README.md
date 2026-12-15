# T-225: live mode, proofs

Branch `feat/live-voice-mode`. Everything that doesn't need the provider's credit is built and tested here; the device proofs below **need the $10 of prepaid OpenAI credit**, which has not been bought, so they are **not run**. No paid call was made while building this: every test runs against a scripted provider.

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| The plugin mints a short-lived credential; the phone holds no provider key | `plugin/cockpit/tests/test_live.py`: `test_only_a_short_lived_credential_reaches_the_phone`, `test_the_app_holds_no_openai_key` (scans `app/`) | passed |
| A read-only bot summary, with no write route | `test_live.py`: `test_the_bot_summary_is_read_only`, `test_a_long_memory_is_capped`; `test_live_hermes.py`: `test_the_bot_summary_reads_the_profiles_memory`, `test_the_bot_summary_of_an_unknown_bot_is_refused` | passed |
| Radio's transcript is its own conversation in the plugin's log, never a bot's history or session, and starts no run (revised 2026-12-15: Burooj, "Its the *app*") | `test_live.py`: `test_radio_keeps_its_own_conversation_and_no_bot_gets_it` (idempotent; read back by `GET /live/history`), `test_a_bad_transcript_is_refused`, `test_a_bot_called_radio_would_share_its_key_so_the_transcript_is_refused`; `test_live_hermes.py`: `test_the_adapter_has_no_way_into_a_bots_session_for_a_live_call` | passed |
| The live voice is Radio, from the bots' summaries (the call's bot at least); name and set are one setting | `test_live.py`: `test_the_live_voice_is_radio_and_knows_the_calls_bot` (no "Hermes" in the prompt), `test_the_name_and_the_bots_it_knows_are_one_setting` | passed |
| Live turns go through the gate first, including the judge's "to whom" | `LiveModeTimelineTest`: `live turns take the gate's judge step, from admitted stretches only` (red before the fix: the judge was never asked) | passed |
| Fallback to direct mode between turns, with the cue | `LiveModeTimelineTest`: refusal mid-sentence, a refused turn goes to the bot, a silent live voice, credit running out mid-speech, refused as the call starts (red first for the first four) | passed |
| The app's live session: credential only, one reply at a time, refusals mapped, nothing said in the logs | `LiveSessionTest` (MockWebServer WebSocket), `LiveProtocolTest`, `HermesBackendLiveTest` | passed |
| The Feel page's mode switch, direct by default | `FeelScreenTest`: `live mode is off until chosen, and the choice is kept`, and the round-trip of every switch | passed |
| "Hey Radio", small talk, time to first audio, transcript in Radio's conversation, credential invalidated mid-call | Device recipe below | not run: needs the $10 of credit, then the device runner |
| Cues re-recorded in a live-voice preset | none | left: the persona is undecided (noted on T-225) |

## Device recipe (needs the $10)

Only after the credit is bought and the plugin is deployed with `extra.live` set (`docs/dev.md`, "Live mode"). Synthetic speech only (`smoke-v18`'s method); nothing of a real conversation is committed: keep the logs on bjslab and commit only counts and times.

1. **Set up.** Feel page → Mode → **Live**. Start a call with Otto from the app.
2. **"Hey Radio" and small talk.** Play the synthetic line "Hey Radio, how's it going?", then "Otto, what a slow morning." Expect: the call screen shows the live picture and the live voice's name; the live voice answers each aloud; `adb logcat -s RadioCall RadioTurnTiming` shows `live: session open`, `turn-end ... live=true` and `live: turn sent chars=N`, never the words.
3. **Time to first audio.** From the same log, `turn-timing ... firstAudioMs=` for each live turn. Record the median and the worst; the target is under 1.5 s.
4. **Transcript in Radio's conversation.** On bjslab, count the rows of `GET /cockpit/v0/live/history` before and after: two more per exchange (`voice_turn` and `live_voice`). `plugin/proof/history-count.sh otto` is unchanged (no bot's history gets them), and the gateway's log shows no turn for those minutes.
5. **Credential invalidated mid-call.** While the live voice is speaking a long answer, revoke the live key's access (or let the credit run out). Expect: the sentence finishes, then the "switching to direct mode" cue; the next turn ("Otto, what time is it?") is answered by Otto in Otto's own voice; the log shows `live: refused reason=...`.
6. **Auto without credit.** Feel page → Mode → **Auto**, with the key removed: the call starts in direct mode with no cue.

Record the results here as counts and times only.
