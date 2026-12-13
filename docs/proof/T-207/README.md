# T-207 proof

Evidence for the walking skeleton's acceptance criteria, gathered on 2026-12-13 on bjslab and the S23+. The plugin installed on bjslab came from commit `8dcb0e1`, and its files are identical to this branch's `plugin/cockpit/`.

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1 | Bot list from the backend | **Passed** | `test_bot_list_is_every_profile_the_gateway_serves` passes in `plugin/test.sh`. `bot-list.png` shows all nine bots on the S23+, Otto first and marked default. |
| 2 | One plugin serves every bot | **Passed** | `one-plugin-every-bot.txt`: with Radio's key, Otto and Rose each answered "ready", and each turn ended in `success`. |
| 3 | A typed message to Otto streams back | **Passed, with a limit** | `otto-reply-streams.mp4` (30 s, video only) shows "say hi in five words" typed and sent. Otto's reply appears in place with the streaming dot, then completes in the same bubble (`otto-reply-final.png`). `otto-reply-events.txt` shows why it does not visibly grow word by word: Hermes Agent sent the whole five-word reply as one partial, then completed it 104 ms later. Growth over several partials is covered by the app test `a streamed reply grows in place, in one message, then completes`. A second recording with a longer prompt was **not run**: the phone had gone back to its lock screen, and the agent stopped rather than keep waking it at night. Since then (review fixes), a real multi-partial stream from Hermes Agent is a captured fixture, and an app test and a Compose screen test show that reply growing in place in one bubble (`review-fixes/README.md`). The device recording is still owed. |
| 4 | Only Radio's key works, and only on the tailnet | **Passed** | `access-check.txt`: no key and a malformed header get 401. A throwaway key gets 200, then 401 on both routes once revoked. Loopback does not answer, and `ss -ltnp` shows only `<bjslab tailnet address>:8643`. |
| 5 | The contract is tested from both sides | **Passed** | Plugin: 19 tests pass with the recorded fixtures unchanged. `plugin-mutation-check.txt`: each of three deliberate breaks turns its named test red, and the suite is green before and after. App: 10 tests pass against MockWebServer and the fake backend, both loaded from the recordings. `app-switch-off.txt`: with the `message.delta` mapping broken, the two stream tests go red. |
| 6 | Hermes Agent's core is untouched | **Passed** | `git -C ~/.hermes/hermes-agent status --short` printed nothing after the install (end of `access-check.txt`). |

`volume.txt` shows media volume at 0 before the recording. It had been 6; that change is logged on bjslab in `/home/admin/.cache/cockpit-radio/phone-settings.log`, with the command to undo it.

## Rerunning

- Plugin tests: `cockpit resources run --profile local-small -- plugin/test.sh`
- Mutation check: `cockpit resources run --profile local-small -- python3 plugin/proof/mutation-check.py`
- App tests: `cockpit resources run --profile local-small -- app/build.sh testDebugUnitTest assembleDebug` (see [docs/dev.md](../../dev.md)).
- Switch-off check: `cockpit resources run --profile local-small -- python3 app/proof/switch-off-check.py`
- Access: `flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock plugin/proof/access-check.sh`
- Phone, with the phone unlocked: `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/phone-proof.sh OUT_DIR ["text" NAME]`

The fixes for the PR #3 reviews have their own evidence in [review-fixes/](review-fixes/README.md).
