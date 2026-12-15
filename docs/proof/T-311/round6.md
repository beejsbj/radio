# T-311, #44 round 6: proof

All phrasings are synthetic. Everything ran on the Mac under one hold of the `radio-mac-gradle` lock
(`round6-gradle.txt`, 2026-12-15): Gradle through `radio-mac-gradle`, and `plugin/test.sh` directly, niced, because
`cockpit resources run` dropped the job again ("queued client process disappeared", exit 70).

## The rule

One turn-wide rule replaces the per-clause rules, in this order:

1. A whole-turn limit anywhere gives Short ("keep it short/brief/quick" with "really", "very" or "super" allowed
   inside, "in short", "in brief", the short length names, "in one sentence", "in a sentence or two"), unless a
   negation turns it down: in the four words before a limit by name, or the two before "keep it short", in its clause.
2. Otherwise a negation anywhere gives Usual: any word ending in "n't", or no, not, never, without, skip, spare, nothing,
   none, less, fewer, stop.
3. Otherwise brevity with no depth gives Short, depth with no brevity gives Long, both or neither give Usual. A bare
   verb is depth only when nothing asks for brevity.

The reported, task, relay and later frames stay, and drop only depth. Deleted: the clause splitting, the refusal reach
and carry, the same-kind cancellation, the corrections, the mixed-part rule and phrase consumption.
`ReplyLengthRules.kt` went from 279 lines to 190, and its lists from 134 entries to 125.

## Red first

The 523f9028 rules against the round-6 table: **70 of 293 rows red**: the 42 rows whose expectation round 6 changes, and 28 of the 36 new rows. The 8 new rows already green there are "I can't talk so keep it short", "no keep it short", "No, keep it short", "I don't know, give me the short version", "I'd rather not hear the long version", "briefly explain it", "explain it in detail" and "walk me through it step by step". Every phrasing from both re-checks that came out Long is among the red rows. `ReplyLengthNeverLongTest` was set aside for this step only, because it reads lists the 523f9028 rules don't have.

## Never Long, generated

`ReplyLengthNeverLongTest` builds its turns from the rules' own lists: 30 depth phrases, 21 negations (the list, plus
"don't", "won't", "can't", "isn't", "shouldn't", "no need", "rather not") and 30 brevity phrases (the limits, "keep it"
with each word and intensifier, and the brevity words). Every depth phrase with a negation, with a brevity phrase, and
with both, in every order, joined by a space or by a comma: 2,520 + 3,600 + 226,800 turns. None is Long. A fourth test
checks the inputs: the lists are not empty, and each depth phrase alone is Long.

## Mutations

Each is one edit to the final rules (`round6-mutations.py`) and one `:call:test` run of `ReplyLengthRulesTest` and
`ReplyLengthNeverLongTest`. All 12 were caught; the property test went red under the four that could make a turn Long.

| Mutation | Rows red | `ReplyLengthNeverLongTest` |
|---|---|---|
| N1: no "n't" suffix rule ("I won't need the long version" goes red) | 55 | red |
| N2: no intensifiers | 3 | red |
| N3: a depth ask overrides a negation | 93 | red (2 of 4) |
| N4: a negated limit still counts | 14 | green |
| N5: a reach of 4 before "keep it" | 1 | green |
| N6: a reach of 2 before a limit by name | 6 | green |
| N7: a negation reaches across punctuation | 2 | green |
| N8: the negation is checked before the limit | 14 | green |
| N9: a bare verb is depth beside brevity | 10 | green |
| N10: both kinds give Long | 9 | red |
| N11: no frames | 43 | green |
| N12: frames drop limits too | 2 | green |

## Every list entry

`python3 docs/proof/T-311/sweep.py`: **125 of 125 caught**, 293 rows (`sweep.txt`).

## Suites at the round-6 rules

- `:call:test`: 775 tests, 0 failed.
- `:app:testDebugUnitTest`: 1305 tests, 0 failed.
- `plugin/test.sh` (with Hermes Agent): 705 passed, 1 skipped.

The commit after the suite run adds only these proof files.

## The 42 changed expectations

None moves towards Long: 25 Long → Usual, 10 Long → Short, 4 Short → Usual, 3 Usual → Short.

| Phrasing | Was | Now |
|---|---|---|
| "quickly add milk" | Usual | Short |
| "explain it in detail but briefly" | Short | Usual |
| "explain it in detail and briefly" | Short | Usual |
| "explain the first part briefly and then the second part in detail" | Long | Usual |
| "explain the plan in detail and briefly mention the risks" | Long | Usual |
| "explain part one briefly, then part two in depth" | Long | Usual |
| "explain part one briefly then part two in depth" | Long | Usual |
| "explain the plan in detail and give me the risks in one sentence" | Long | Short |
| "explain the plan briefly but the risks in detail" | Long | Usual |
| "briefly, explain the plan in detail" | Short | Usual |
| "explain the plan in detail briefly" | Short | Usual |
| "the short version, no wait, explain it fully" | Long | Short |
| "briefly, actually, walk me through it" | Long | Short |
| "keep it short, I mean, explain it properly" | Long | Short |
| "in one sentence, sorry, explain it in detail" | Long | Short |
| "the gist, scratch that, the long version" | Long | Short |
| "the short version, on second thought, the long version" | Long | Short |
| "keep it short, make that the long version" | Long | Short |
| "the gist, or rather the long version" | Long | Short |
| "I don't understand, can you explain it" | Long | Usual |
| "I don't get it, explain" | Long | Usual |
| "No, walk me through it again" | Long | Usual |
| "Not quite, tell me more" | Long | Usual |
| "don't worry, explain it" | Long | Usual |
| "never mind, explain it" | Long | Usual |
| "actually never mind, explain it fully" | Long | Usual |
| "I'm not sure, can you explain" | Long | Usual |
| "No, explain it to me fully" | Long | Usual |
| "no explain it again" | Long | Usual |
| "no no explain it again" | Long | Usual |
| "explain it properly, not in one sentence" | Long | Usual |
| "walk me through it not in one sentence" | Long | Usual |
| "not the short version but the long version" | Long | Usual |
| "don't explain it in detail just give me the gist" | Usual | Short |
| "don't explain it actually explain it in detail" | Long | Usual |
| "don't explain it in detail but walk me through the steps" | Long | Usual |
| "I want the long version, not the short version" | Long | Usual |
| "I said explain it in detail, not just the gist" | Long | Usual |
| "I don't want the short version, explain it properly" | Long | Usual |
| "tell my brother to quickly explain it" | Usual | Short |
| "explain it but don't go into too much detail" | Long | Usual |
| "walk me through it in detail, but keep it to one sentence" | Long | Short |
