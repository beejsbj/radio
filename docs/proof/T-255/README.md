# T-255 part 1: the phone's addressing rules, items 1-5

`AddressingQualityTest` on `main` (`b939c84`) and on this branch. "False switch": the rules moved a turn that should have stayed, or moved it to the wrong bot. "Miss": the turn should have moved and the rules left it.

| Set | | Right | False switches | Misses |
|---|---|---|---|---|
| The 92 lines of T-215 | before | 87 | 2 (43, 77) | 3 (48, 59, 80) |
| | after | 87 | 2 (43, 77) | 3 (48, 59, 80) |
| The 60 `fresh-dev` lines (T-255) | before | 50 | 5 (1010, 1013, 1035, 1053, 1060) | 5 (1006, 1011, 1031, 1034, 1047) |
| | after | 60 | 0 | 0 |

`phone-rules-before.json` and `phone-rules-after.json` are the test's report for each. The floors in `AddressingQualityTest` are now 87 / at most 2 false switches (earlier sets) and 60 / 0 (`fresh-dev`).

- **60 of 60 is a tuned number.** The rules were fixed with those lines in view, so it says the fixes work on them, not how they do on lines they haven't met. The 50 of 60 before is the honest figure.
- **The 92 lines didn't move.** Two of them (54, 92) first regressed under the new comma rule and the new relation rule, and were fixed by checking a greeting before a relation, and by adding bare imperatives ("scrap", "cancel", "take"...) to the ask openers.
- **Known cost.** A name followed by "is the...", "is there..." or "is that..." with no comma now reads as a question, so "Rose is the best cook I know" switches to Rose. It is the price of item 4 ("Rose is it going to rain"); the other statements probed ("Rose is coming over", "Rose has the car", "Rose is my sister") stay.

Also run on the final commit: `:call:test` and `:app:testDebugUnitTest` pass; `assembleDebug` builds (logs here).

## Round 2

`statements-table.md` has the 24 new statement lines, by rules version, and the choice on "the", "there", "that". Final-commit runs on the Mac lane: `:call:test` (151 tests, 0 failures) and `:app:testDebugUnitTest` pass, `assembleDebug` builds. `phone-rules-round2.json` is the report: earlier 87 / 2 false switches / 3 misses, fresh-dev 60 / 0 / 0, statements 19 / 0 / 5.

## Round 3

`statements-table.md` ends with the round-3 table: "the" is out of the question words (fresh-dev floor 57, deliberately), "no" and "a lot"-type amounts are out of "is there". Final-commit runs on the Mac lane: `:call:test`, `:app:testDebugUnitTest` pass, `assembleDebug` builds. `phone-rules-round3.json` is the report.
