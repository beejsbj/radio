# T-311, #44 round 8: proof

All phrasings are synthetic. Everything ran on the Mac under one hold of the `radio-mac-gradle` lock on 2026-12-15
(`round8-gradle.txt`). Gradle went through `radio-mac-gradle`. `plugin/test.sh` went through `cockpit resources run`
first, which dropped it again ("queued client process disappeared", exit 70), so it ran directly, niced.

## The rule

Long is earned (round 7) and asked (round 8). Only a listed depth phrase gives Long, and only after an asking verb
in its clause:
- the depth phrases: `DEPTH` ("in detail", "step by step", "fully"…) or a long length name, `LONG_NAMES` ("the long
  version", "the full story"…);
- the asking verbs, `ASKING`: explain, walk, tell, give, go, talk, describe, break, run, take, expand, elaborate,
  cover.

It is never Long in a turn with a negation or a word of brevity. In detail:
- An asking verb straight after "I", "he", "she", "they" or "it" is a statement: "did she go into detail" is Usual.
- A depth phrase alone in its clause, give or take "please", "and", "then", "the" or "a", takes the asking verb of
  the clause just before it in its sentence. That clause's frames apply: "walk me through how it works, step by step"
  is Long, and "tell Sam to explain it, in detail" is Usual.
- A long length name with "text", "send", "post", "write" or "email" in its clause, or in the asking verb's clause,
  is Usual: "text me the long version".
- New refusals: cannot, nay, nor, neither, nobody (40 words).
- New vetoes: min, mins, secs, lines, liner, busy, overview, recap, digest, sum, compact, crisp, abridged, and the
  stems terse and condens.

`ReplyLengthRules.kt` went from 184 lines to 236, and its lists from 145 entries to 193.

## The first suite run went red, and why

The first batch at 925503f6 ran the same steps. Its `:call` suite failed one test:
`ReplyLengthTimelineTest` "a walkthrough comes long, and the next question is short again". The turn "walk me through
how it works, step by step" was Usual, because the comma put "step by step" in a clause with no asking verb. Speech to
text writes that comma, so the rule changed (7aeaa8cf, the lone-clause rule above), rather than the test. 14 rows
pin it. The batch in `round8-gradle.txt` is the rerun at 7aeaa8cf.

## Red first

The 10f1a3bf rules against the round-8 table fail **120 of 552 rows**:
- the 16 changed expectations;
- **all 69 phrasings from both round-7 re-checks' blocker sections** (Sonnet 6353759091, Opus 6353782610);
- 35 of the other 86 new rows. The other 51 pass at 10f1a3bf too: rows whose depth is asked, which guard that Long
  stays reachable, and rows that make the sweep catch an entry.

`ReplyLengthNeverLongTest` was set aside for this step only, because it reads lists the 10f1a3bf rules don't have
(`LONG_NAMES`, `ASKING`).

## Never Long

`ReplyLengthNeverLongTest` has eight tests, all green.
- **From the rules' own lists:** each of the 22 depth phrases and long length names, asked ("explain it in detail",
  "give me the long version"), combined in every order, joined by a space or a comma:
  - with each of 47 negations: 4,136 turns;
  - with each of 76 words or asks of brevity: 6,688 turns;
  - with one of each: 943,008 turns.
- **The open vocabulary:** filler, bare verbs, and brevity or refusals in unlisted words, with no depth phrase: 115,558
  turns. This is a regression guard for bare verbs. It can't fail any other way, as Sonnet said.
- **The 94 quoted turns** of the round-6 re-checks.
- **New in round 8: a depth phrase with no asking verb before it.** Each of the 22 phrases in 29 frames, each bare,
  after "okay so", before "please" and between "hey," and ", thanks": 2,552 turns. The frames:
  - status questions: "is my phone {p} charged";
  - other senses: "I like the {p}", "play {p}", "what's the {p} forecast";
  - refusals in unlisted words: "ditch the {p}, explain it", "the {p} can wait", "{p}? hard pass";
  - an asking verb only after it: "the {p} takes ages to go through";
  - text: "text me {p}".
- **New in round 8: a length name to be sent in text.** Each of the 9 long length names in six frames with an asking
  verb ("go ahead and text me the {p}", "give me the {p} in a text"): 54 turns.
- **A check that the inputs are not empty, and that each asked depth phrase alone is Long.**

None is Long.

## Mutations

Each rule mutation is one edit to the final rules (`round8-mutations.py`), followed by one `:call:test` run of
`ReplyLengthRulesTest` and `ReplyLengthNeverLongTest`. The note mutation puts the round-7 long-note text back ("a few
short sentences with the rest offered in text") and runs `plugin/test.sh cockpit/tests/test_reply_length.py`.

All 14 were caught.

| Mutation | Table rows red | `ReplyLengthNeverLongTest` red |
|---|---|---|
| R1: no asking verb needed (the brief's mutation) | 73 | **a depth phrase with no asking verb before it** |
| R2: no "cannot" (the brief's mutation) | 2 | none |
| R3: no text frame | 7 | a length name to be sent in text |
| R4: no subjects | 6 | none |
| R5: an asking verb in any clause counts | 4 | none |
| R6: an asking verb after the phrase counts too | 2 | a depth phrase with no asking verb before it |
| R7: no "nobody" | 1 | none |
| R8: no lone-clause rule | 7 | none |
| R9: frames checked only at the depth phrase, not at the clause before | 3 | none |
| S2: no veto on Long | 56 | depth with brevity |
| N3: a depth phrase overrides a negation | 58 | depth with a refusal; with a refusal and brevity; quoted turns |
| N4: a negated limit still counts | 14 | none |
| N11: no frames | 32 | none |
| Note: the round-7 long-note text | | `test_the_long_note_lifts_only_the_usual_style_never_his_own_words` red, 8 others pass |

## Every list entry

`python3 docs/proof/T-311/sweep.py`: **193 of 193 caught**, with 552 rows (`sweep.txt`). At first, 35 entries survived
the round-8 rules: 25 negations, 5 long length names, "the reasoning", "min", "lines", "wants" and "wanted". Their
older rows put the depth phrase in a clause with no asking verb, so those rows were Usual without the entry. Each
entry got a row with depth asked ("skip the intro and explain it in detail", "give me the full version").

## Suites at the final rules (7aeaa8cf)

- `:call:test`: 1050 tests, 0 failed (`ReplyLengthRulesTest` 552, `ReplyLengthNeverLongTest` 8).
- `:app:testDebugUnitTest`: 1310 tests, 0 failed.
- `plugin/test.sh` (with Hermes Agent): 705 passed, 1 skipped.

The commits after the suite run change only docs and proof files.

## The 16 changed expectations

None is towards Long.
- **9 Long → Usual**, a depth phrase with no asking verb: "I want the full explanation", "in detail please", "more
  detail", "what's the reasoning", "what was your reasoning", "the longer version please", "the full version", "a
  longer answer please", "the full answer".
- **6 pinned rows, Long → Usual**: "what's the detailed forecast", "how detailed is the report", "write a detailed
  report", "write a detailed report and email it to me", "do the migration step by step", "what does it say about
  the long version".
- **1 Usual → Short**: "explain part one briefly, then part two in depth". After the comma, "in depth" has no asking
  verb, and the clause is not the phrase alone.

## T-360

The long note (`LONG_SCOPE`) lifts "any limit on length the usual style of a call sets, such as a count of sentences
or offering the rest in text". It no longer describes the usual style as "a few short sentences".
`SPOKEN_STYLE_NOTE` is unchanged. The plugin test checks that the long note names no sentence count. Comments and
docs that called Usual "short" or "already brief" now say "the usual spoken style".
