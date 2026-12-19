# T-311, #44 round 5: proof

All phrasings are synthetic. Everything ran on the Mac under one hold of the `radio-mac-gradle` lock
(`round5-gradle.txt`, 2026-12-15): Gradle through `radio-mac-gradle`, and `plugin/test.sh` directly, niced, because
`cockpit resources run` dropped the job ("queued client process disappeared").

## The rule

A refusal never flips a length: an ask after a refusal word in its part decides nothing, and past "and" or "then" the
refusal still covers asks of the kind it turned down. A whole-turn limit ("keep it short", "in short", the short length
names) always gives Short. The reach and joining-word code is deleted: `ReplyLengthRules.kt` went from 289 to 279
lines, and its lists from 162 entries to 134.

## Red first

The f9eb210d rules against the round-5 table: **43 of 257 rows red**. They include 13 of the 14 rows the round-5
design named; the 14th, "explain it in detail but keep it brief" with no comma, was already Short at f9eb210d. 25 of
the red rows are expectations round 5 changes on purpose; the round-5 comment and the PR body list them.

## Mutations

Each is one edit to the final rules (`round5-mutations.py`) and one `:call:test` run of `ReplyLengthRulesTest`. All 14
were caught:

| Mutation | Rows red |
|---|---|
| R1: no clause-wide neutralising (a refusal does nothing) | 67 |
| R2: no "doesn't" | 1 ("it doesn't have to be detailed") |
| R3: no whole-turn override | 5 |
| R4: "and", "then", "but" don't end a refusal | 4 |
| R5: a correction doesn't end a refusal | 1 |
| R6: a refused ask cancels nothing | 2 |
| R7: a bare "no" before a verb refuses it | 2 |
| M2: a phrase doesn't use up its words | 1 |
| M8: brevity on one part never gives Long | 7 |
| M9: brevity needn't have words of its own | 4 |
| M10: the verb alone counts as depth for a part | 1 |
| M11: brevity and depth may share a part | 1 |
| R8: a refusal doesn't carry past "and" to asks of its kind | 2 |
| R9: "but" carries a refusal too | 1 |

## Every list entry

`python3 docs/proof/T-311/sweep.py`: **134 of 134 caught**, 257 rows (`sweep.txt`).

## Suites at the round-5 rules

- `:call:test`: 687 tests, 0 failed.
- `:app:testDebugUnitTest`: 1300 tests, 0 failed.
- `plugin/test.sh` (with Hermes Agent): 705 passed, 1 skipped.

The commits after the suite run add only these proof files.
