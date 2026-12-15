# T-301: a plugin route that stops one bot turn

`POST /cockpit/v0/bots/{bot}/turns/{turn}/stop` signals one running turn through Hermes Agent's own per-session interrupt (`interrupt_session_activity`, the voice-interrupt path). Contract: `docs/contract/v0.md` "Stopping one turn". Design, the one non-public piece, and undo: `docs/dev.md` "Stopping one turn (T-301)".

## Results (Mac, no paid turn, nothing deployed)

| Criterion | Proof | Result |
|---|---|---|
| Stopping turn A leaves turn B, the session's queued message and background work running | `plugin/test.sh cockpit/tests/test_turn_stop_hermes.py` (Hermes Agent's real adapter dispatch; a stand-in for the runner's turn): Rose's turn is not interrupted, Otto's queued message runs next, a background task survives, no `/stop` command reached the gateway, and `cancel_session_processing` / `cancel_background_tasks` are never called | **Passed.** Red first: `plugin-test-red.txt` (the route did not exist); green: `plugin-tests-green.txt` |
| Stopping a finished turn is a no-op | same file: `already_finished`, and the old id never stops the next turn of the same bot | **Passed** |
| An unknown id is refused | same file: 404 `unknown_turn`, also for another bot's id; 404 `unknown_bot`; 401 without a key; 503 `stop_unavailable` when nothing could be signalled | **Passed** (fixtures `turn-stop-*.json`, `turn-unknown.json`) |
| No production log carries message text | `test_the_log_names_the_bot_and_never_the_words` (the log line names the bot and the turn id only) | **Passed** |
| The app's client | `HermesBackendStopTurnTest` (7 tests: path, method and key, both results, 404, 503, a result it does not know, the 501 default, and the fake's record) via `radio-mac-gradle :app:testDebugUnitTest --tests '*HermesBackendStopTurnTest*'` | **Passed** (7 of 7). Its red was a compile failure: `stopTurn` did not exist |
| A take-back calls the route exactly once | needs #34's take-back (not on `main`) | **Not run:** lane A wires it after #34 lands. `FakeBackend.turnStops` records each call for that test |
| The route stops a real turn on the live gateway | recipe below | **Not run:** needs a deploy, and Burooj's yes (the turn bills) |

## Live recipe on bjslab (deploy first; one real, long bot turn: Burooj's yes)

1. Deploy (the orchestrator): `$lock plugin/install.sh`, then `$lock plugin/restart-gateway.sh T-301 "stop one turn"` (`docs/dev.md`, "Installing the plugin on bjslab").
2. Run, with a device key file (see `plugin/proof/ask-bot.sh`'s header), against a bot that is not busy with anything else:
   ```sh
   plugin/proof/stop-turn-check.py KEY_FILE cook
   ```
   It sends one long synthetic request ("count from 1 to 400 with a sentence each", no tools), waits for `turn.started`, stops that turn after 3 s, and prints counts and timings only. Expect `stop -> 200 result=stopping`, `turn.completed` within a few seconds, no new text of that turn more than 5 s after the stop answer, the highest line number reached across all of the turn's text under 200 (half of the 400 asked for), `stop again -> 200 result=already_finished`, and `PASS` (exit 0). The check measures whether the bot *stopped generating*, not whether a message was delivered: the plugin completes the turn's open message (the partial reply) when the turn ends, so a `message.completed` after the stop is normal and is only counted. `FAIL` (exit 1): text keeps arriving after the 5 s, or the text reaches line 200, or an error answer. If the first stop already says `already_finished`, the reply had gone out before the stop and nothing was tested: `INCONCLUSIVE` (exit 3), so rerun with a longer prompt. The rule and what it measures are tested offline in `test_stop_turn_check.py`; only counts are printed, never reply text.
3. Beside it (still synthetic): with Rose and Cook each running a turn at once, stop only Cook's; Rose's must still finish with its reply. (Run the check for `cook` while a second long request to `rose` is sent by `plugin/proof/ask-bot.sh`.)
4. Background work (the live half of "leaves background processes running"): ask a bot with a terminal to start a harmless background process (`sleep 600`), then stop a later turn of the same bot with the route and check `ps` still shows the sleep. Then end it. Not run.
5. Core: `git -C ~/.hermes/hermes-agent status --short` prints nothing.
6. Keep the check's lines on bjslab; commit only counts and PASS/FAIL (T-274).

## Not checked

- That Hermes Agent's real agent stops and discards the reply when the adapter's interrupt is set with no message pending: read in the source (`gateway/run_turn.py`, the interrupt monitor, `agent.interrupt`, "Interrupted: discard the response"), not run. Steps 2 to 4 are the proof.
- The version on bjslab differs from the Mac's Hermes Agent the tests ran against; the pinning test says which call moves if one does.
- `stop-turn-check.py` itself has not been run: it only talks to the live gateway.
