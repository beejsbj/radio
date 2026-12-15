# T-297: every bot answers a call in short spoken style

Route chosen: the cockpit plugin sets the short spoken-style note as the event's `channel_prompt` for `voice_turn` and `voice_message` (`plugin/cockpit/spoken_style.py`, `CockpitAdapter.send_text`). No profile is touched; no plugin is installed in any profile; Hermes Agent's core is untouched. Why, cost and undo: `docs/dev.md`, "Every bot answers a call in short spoken style (T-297)".

## What ran on the Mac (no paid turn, no bjslab change)

| Criterion | Proof | Result |
|---|---|---|
| Every served bot speaks briefly | `plugin/test.sh cockpit/tests/test_spoken_style_hermes.py`: a fake profile tree (the default profile and eight profiles, none with a plugin), a `voice_turn` and a `voice_message` to each | **Passed.** Red first for the stated reason: `plugin-test-red.txt` (`accountant: no spoken style on a voice_turn`, with the adapter line removed), green: `plugin-tests-green.txt` (588 passed, 1 skipped; the skip is the test that needs Otto's own plugin on this machine) |
| Typed messages are unchanged | `test_a_typed_message_to_every_served_bot_keeps_its_normal_style`: `channel_prompt` is None and the type is text for every served bot | **Passed** |
| The note never enters the words | `test_the_note_rides_beside_the_words_never_in_them`: the event's text and Radio's history row hold only the transcript | **Passed** |
| The live check itself works | `cockpit/tests/test_spoken_reply_check.py` (11 cases: short plain replies pass; lists, headings, code, links, bold, over 3 sentences, over 60 words fail; the reply is never printed) | **Passed** |
| Core untouched | `git -C ~/.hermes/hermes-agent status --short` on bjslab, read-only, today, before any deploy | **Passed (before deploy):** printed nothing. `install.sh` checks it again after the install, as it always does |
| Reversible | Steps are in `docs/dev.md`. The run on bjslab needs a deploy | **Not run:** needs the orchestrator to deploy and undo once (steps below) |
| On the live gateway: Otto, Rose and Cook, the same voice turn | Needs a deploy, and each is a real bot turn | **Not run:** needs the deploy, and Burooj's yes for three paid bot turns (steps below) |

## Recipe on bjslab (deploy first; each bot turn is a real, paid turn: needs Burooj's yes)

The limit used by the check: at most **60 words, 3 sentences and 3 lines**, and no Markdown list item, heading, code, link or emphasis. It prints counts only, never the reply.

1. Deploy (the orchestrator): from this branch's merge commit,
   ```sh
   lock="flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock"
   $lock plugin/install.sh
   $lock plugin/restart-gateway.sh T-297 "spoken style for every bot"
   ```
2. Before and after: for each of `otto`, `rose`, `cook`, with a device key file (see `plugin/proof/ask-bot.sh`'s header):
   ```sh
   RAW_OUT=/mnt/server-ssd/BJsWorkspace/scratch/t297-$bot.sse KIND=voice_turn \
     plugin/proof/ask-bot.sh KEY_FILE $bot "what can you help me with today?"
   plugin/proof/spoken-reply-check.py /mnt/server-ssd/BJsWorkspace/scratch/t297-$bot.sse
   ```
   Expected after the deploy: PASS for all three. Before it (on `main`), Rose fails. Keep the `.sse` files and the check's lines on bjslab; commit only the counts and PASS/FAIL (T-274). The `message.completed` event is stored as text only.
3. Timing (the cost of switching): the first answer of a call after a typed message, against a second voice turn straight after it. With `cook`, send a typed message and wait for its reply; then send a voice turn (`KIND=voice_turn`) and note the seconds from the POST to `turn.completed` in the stream (the `at` times of `turn.started` and `turn.completed`, or `time` around `ask-bot.sh`); then send a second voice turn and time it the same way. The first should be the slower: the difference is the agent rebuild plus the uncached conversation, once per switch. Do the same after a voice turn followed by a typed one. Record the seconds (counts and timings only) on T-297: Burooj decides from them whether the cost is acceptable.
4. Typed, unchanged: the same question without `KIND` to Rose; the reply keeps her written style (the check is not for this one: expect it may FAIL, which is the point).
5. Core: `git -C ~/.hermes/hermes-agent status --short` prints nothing.
6. Undo, run once, then reapply (see `docs/dev.md`, "Undo"): in the install checkout, `git switch -c undo-spoken-style origin/main`, `git revert` the T-297 commit, `$lock plugin/install.sh`, `$lock plugin/restart-gateway.sh T-297 "undo spoken style"`; repeat step 2 for Rose with `KIND=voice_turn` (a written reply is expected again, so the check may FAIL; a session whose last turn was spoken may keep the note until its next message). Then `git switch main` (at `origin/main`), `git branch -d undo-spoken-style` (safe form only; if it refuses, stop and report it, never force), install and restart again. End by checking `git rev-parse HEAD` equals `git rev-parse origin/main` in that checkout and `~/.hermes/plugins/cockpit/INSTALLED_FROM` names it.

## Not checked

- Whether Hermes Agent, at the version on bjslab, adds `channel_prompt` to the system prompt for the cockpit platform's turns, end to end. The field's contract (`gateway/platforms/event.py`: "applied at API call time, never persisted to transcript") and the code path (`_pinned_channel_inputs` -> `_combined_ephemeral_prompt`) were read, not run: running it needs a bot turn. Steps 2 to 3 above are the proof.
- The cost of switching between spoken and typed turns (a rebuilt cached agent, an uncached conversation once): not measured; step 3 measures it.
