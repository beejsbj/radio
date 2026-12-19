# T-311, #44 round 4: proof

All phrasings are synthetic. Gradle ran on the Mac through `radio-mac-gradle`, every step under one hold of its lock
(`round4-gradle.txt`, 2026-12-15).

## Red first

The round-3 rules (af2ea6d3) against the round-4 table: **25 of 227 rows red**. They include all nine phrasings from the
round-3 re-checks' table ("don't explain it in detail", "no need to explain it in detail", "don't walk me through it step
by step", "don't give me the long version", "don't tell me the long version", "spare me the long version", "don't be so
detailed", "don't give me the short version", "explain it properly, not in one sentence"). The other 202 rows pass on
both.

## Rule mutations

Each mutation is one edit to the final rules (`round4-mutations.py`) and one `:call:test` run of `ReplyLengthRulesTest`.
All 11 were caught:

| Mutation | Rows red | One of them |
|---|---|---|
| M1: a refusal reaches only the first ask | 7 | "don't explain it in detail" |
| M2: a phrase doesn't use up its words | 1 | "tell my brother to quickly explain it" |
| M3: a correction doesn't end a refusal's reach | 1 | "don't explain it actually explain it in detail" |
| M4: no "spare" | 1 | "spare me the long version" |
| M5: no "skip" | 1 | "skip the long version" |
| M6: no "never" | 1 | "never give me the long version" |
| M7: no "stop" | 1 | "stop with the long version" |
| M8: brevity on one part never gives Long | 5 | "explain the plan in detail and briefly mention the risks" |
| M9: brevity needn't have words of its own | 3 | "keep it short, and explain the second part in detail" |
| M10: the verb alone counts as depth for a part | 1 | "explain the backup and restore briefly" |
| M11: brevity and depth may share a part | 1 | "explain it in detail but briefly" |

## Every list entry

`python3 docs/proof/T-311/sweep.py` deletes each of the 162 entries in turn: **all 162 caught**, 228 rows (`sweep.txt`).
Before this round's rows: 85 of 167 survived. At round 3: 101 of 165.

## A late fix

"don't bother explaining it in detail" gave Long: "explaining" stood between the refusal and its first ask. It is now a
joining word, with a row; that row was red on the rules above and is green after the fix.

## Suites at the round-4 head

- `:call:test`: 658 tests, 0 failed (657 before the late fix's row).
- `:app:testDebugUnitTest`: 1300 tests, 0 failed.
- `plugin/test.sh` (with Hermes Agent, on the Mac): 705 passed, 1 skipped.
