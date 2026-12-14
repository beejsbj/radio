# T-255 round 2: the 24 statement lines (`"set": "statements"`)

Right / false switches / misses, by rules version. Lines written by a separate agent after round 1; not used to tune round 1.

| Rules | Right | False switches | Misses |
|---|---|---|---|
| `main` (`b939c84`) | 16 | 0 | 8 |
| Round 1 (`4f1e5ec`) | 16 | 5 (2001, 2002, 2005, 2009, 2010) | 3 (2015, 2016, 2024) |
| Round 1 without "the", "there", "that" in `QUESTION_SUBJECTS` | 14 | 2 (2009, 2010) | 8 |
| **Round 2** | **19** | **0** | **5 (2007, 2008, 2015, 2016, 2024)** |

Other sets under round 2: the 92 earlier lines 87 right, 2 false switches, 3 misses (unchanged); the 60 fresh-dev lines 60, 0, 0 (unchanged). Round 2 with "the" also dropped: statements 19/0/5 (no change), fresh-dev 57/0/3 (loses 1006, 1011, 1047).

## Choice on "the", "there", "that"

- **there:** narrowed, not dropped. "Name is there" asks only with an existential after it (any, anything, enough, some, a...). That removes 2001 and 2002 and keeps 2003, 2004, 2023 and "Cook is there enough flour". Dropping it outright would lose those too (14 right, 8 misses).
- **that:** dropped. No labelled line needed it.
- **the:** kept. No statement line has the shape "Name is the...", so these 24 lines don't measure it; it earns 3 of the 60 fresh-dev lines (1006, 1011, 1047) and costs a known false switch I can only probe by hand ("Rose is the best cook I know"). That is a judgment on numbers I can't produce, not a measurement; the one-word change to reverse it is in `QUESTION_SUBJECTS`.
- **does, isn't, isnt:** dropped from `QUESTION_AUXILIARIES` (Opus 1). They fix 2005; they lose 2007 and 2008, two misses.

## Round 3 (after the round-2 re-checks)

Both re-checks scored "Name is the ..." lines that round 2 could not tell apart (Hydrogen's 8 split 4 and 4, Opus's 10 split 5 and 5), and round 2 false-switched every statement among them. By the rule that a false switch is worse than a miss, round 3 drops "the" from `QUESTION_SUBJECTS`.

| Rules | Earlier 92 (right/false/miss) | Fresh-dev 60 | Statements 24 |
|---|---|---|---|
| Round 2 (`2e54685`) | 87 / 2 / 3 | 60 / 0 / 0 | 19 / 0 / 5 |
| **Round 3** | **87 / 2 / 3** | **57 / 0 / 3** (1006, 1011, 1047 now misses) | **19 / 0 / 5** |

Also in round 3: "no" is out of the existential words, and "a lot", "a bit", "a couple", "a few", "a little" don't count as "is there a ..." (Opus 2). No labelled score changed with it. Known and left: "Yes, hi Rose, what's for dinner" is a miss, and "hey Otto, hi Rose, ..." goes to Otto. Both are safe or rare.
