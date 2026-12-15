# T-360: spoken style without a length cap

The note keeps the spoken form (plain, conversational words; no lists, headings, markdown, links, code or emoji) and drops "one to three short sentences" for "match the length to the conversation", and keeps the offer to post in the chat what is better read than heard (a recipe, steps, a command, a link, code), whatever the length. T-297's checker checks form only. Synthetic replies only. Run on the Mac, directly at low priority (`nice -n 19 plugin/test.sh ...`).

| Step | Result |
|---|---|
| Red on `origin/main` (new tests, old note and checker) | 7 failed, 39 passed: the note has no cap; the note asks to match length; each bot gets the new note on `voice_turn` and `voice_message` (2); the checker passes a 120-word plain reply; passes a long multi-paragraph plain reply; takes no length argument |
| Green | 47 passed (`test_spoken_style_note.py`, `test_spoken_style_hermes.py`, `test_spoken_reply_check.py`) |
| Mutation 1: put "Use one to three short sentences." back in the note | 3 failed: the no-cap test and both bots-get-the-note cases |
| Mutation 2: the checker counts words again (`ok = words <= 60 and not found`) | 2 failed: the 120-word reply and the long multi-paragraph reply |
| Full plugin suite | 718 passed, 1 skipped (the skip needs Otto's own plugin on that machine) |
| `:app`, `:call` | Not run: no app code touched |
| Live bot turn | Not run: needs the deploy (the orchestrator's, after merge) and a paid turn |
