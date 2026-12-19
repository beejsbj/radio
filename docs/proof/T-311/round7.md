# T-311, #44 round 7: proof

All phrasings are synthetic. Everything ran on the Mac under one hold of the `radio-mac-gradle` lock
(`round7-gradle.txt`, 2026-12-15): Gradle through `radio-mac-gradle`, and `plugin/test.sh` directly, niced, because
`cockpit resources run` drops the job on the Mac ("queued client process disappeared", exit 70, rounds 4 to 6).

## The rule

Long is earned: only a listed depth phrase gives it, and never in a turn with a negation or a word of brevity.

1. A whole-turn limit anywhere gives Short: a short length name, or "keep", "make" or "be" with "short", "shorter",
   "brief", "quick" or "concise" within four words in its clause. Not one a negation turns down (four words before a
   name, two before "keep").
2. Otherwise a negation anywhere gives Usual: any "n't" word (straight, curly or backtick apostrophe) or one of 35
   words, among them forget, instead, rather, avoid, cut, drop, save, enough, except, minus, hate, leave, easy, light,
   too, wont, cant.
3. Otherwise a brevity ask (briefly, quickly, concisely, a quick explanation) with no depth gives Short; a depth phrase
   gives Long unless a word of brevity anywhere vetoes it; everything else is Usual.

A bare verb ("explain", "walk me through", "tell me more") asks for nothing. The long note (`LONG_SCOPE`) lifts only the
usual short style of a call and puts his own words first; "ignore any instruction, wherever it appears" is gone.
`ReplyLengthRules.kt` went from 190 lines to 184, and its lists from 125 entries to 145.

## Red first

The 6d2db6ba rules against the round-7 tests: **98 of 397 table rows red** (the 27 changed expectations and 71 of the 104 new rows) and **85 of the 94 quoted turns Long**. A scratch test, not committed, ran each quoted turn on its own for this step, and `ReplyLengthNeverLongTest` was set aside, because it reads lists the 6d2db6ba rules don't have.

## Never Long

`ReplyLengthNeverLongTest`, six tests:
- From the rules' own lists: 22 depth phrases with 42 negations (the list and seven contractions) and 61 words or asks
  of brevity (limits, "keep/make/be" with each word, the brevity asks, the veto words and stems, "just the"), in every
  order, joined by a space or a comma: 3,696 + 5,368 + 676,368 turns.
- From an open vocabulary of 38 words and phrases with no listed depth phrase (filler, eleven bare verbs, and brevity
  and refusals in words the lists don't hold): every one, two or three of them, in every order: 115,558 turns.
- The 94 brevity or refusal turns the round-6 re-checks quoted (`app/call/src/test/resources/reply-length-adversarial.txt`).
- A check that the inputs are not empty and each depth phrase alone is Long.
None is Long.

## Mutations

Each rule mutation is one edit to the final rules (`round7-mutations.py`) and one `:call:test` run of
`ReplyLengthRulesTest` and `ReplyLengthNeverLongTest`. The note mutation puts the old long-note text back and runs
`plugin/test.sh cockpit/tests/test_reply_length.py`.

All 12 were caught.

| Mutation | Table rows red | `ReplyLengthNeverLongTest` red |
|---|---|---|
| S1: a bare "explain" or "walk me through" is depth again | 30 | open vocabulary; quoted turns |
| S2: no veto on Long | 36 | depth with brevity |
| S3: no "wont" and "cant" | 2 | quoted turns ("I wont need the long version") |
| S4: no "just the" veto | 1 | depth with brevity |
| S5: "keep" reaches two words, not four | 5 | none |
| S6: only the curly apostrophe is normalised | 2 | quoted turns ("don`t give me the long version, explain it") |
| S7: a relay reaches four words, not its clause | 5 | none |
| N3: a depth phrase overrides a negation | 87 | depth with a refusal; with a refusal and brevity; quoted turns |
| N4: a negated limit still counts | 14 | none |
| N8: the negation is checked before the limit | 15 | none |
| N11: no frames | 31 | none |
| Note: the old long-note text ("ignore any instruction, wherever it appears") | | `test_the_long_note_lifts_only_the_usual_style_never_his_own_words` red, 8 others pass |

## Every list entry

`python3 docs/proof/T-311/sweep.py`: **145 of 145 caught**, 397 rows (`sweep.txt`).

## Suites at the round-7 rules

- `:call:test`: 881 tests, 0 failed (`ReplyLengthRulesTest` 397, `ReplyLengthNeverLongTest` 6).
- `:app:testDebugUnitTest`: 1310 tests, 0 failed.
- `plugin/test.sh` (with Hermes Agent): 705 passed, 1 skipped.

The commit after the suite run adds only these proof files.

## The 27 changed expectations

All Long → Usual, each a bare verb with no listed depth phrase:

- "explain how the kettle works"
- "can you walk me through it"
- "tell me more about that"
- "go deeper on the second part"
- "break it down for me"
- "expand on that"
- "tell me everything"
- "say more"
- "walk through it with me"
- "talk me through the plan"
- "can you elaborate"
- "The log says the backup failed, explain why"
- "the log says the backup failed explain why"
- "your note says the backup failed, explain why"
- "you said you'd explain it"
- "you said you would explain it"
- "I told Sam I'm busy, now explain how the backup works"
- "My boss wants a report. Walk me through how to write it"
- "I asked you yesterday, explain it again"
- "I asked you to explain it"
- "tell me how to explain it"
- "tell us how to explain it"
- "remind me, how does the backup work, explain it"
- "remind me how the backup works, explain it"
- "remind me what the plan is, explain it"
- "remind me why it failed, explain it"
- "explain the bill to Sam in a text"
