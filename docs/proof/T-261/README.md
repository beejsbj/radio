# T-261 proofs: Feel marker follow-ups

Every test uses synthetic lines. The red run is the new tests on `origin/main` at `cd81f2b`, before any fix: `red/tests-before-fix.txt`.

| # | Criterion | Proof | Red first | Result on the final commit |
|---|---|---|---|---|
| 1 | Lead-in words ("Okay, Radio, …", "Hey Radio …", "Um, radio …", "So Radio …") and an unpunctuated "…too long radio that felt off" make the marker; "on the radio, that felt off" stays Burooj's words | `FeltOffTest`: 4 new tests. `FeelTimelineTest`: "Okay, Radio, that felt off" marks…, and an unpunctuated marker at the end of a turn… | 3 FeltOffTest and 2 timeline tests failed. "radio as a thing" passed both ways; it guards against over-matching | passed |
| 2 | A spotter hit counts only for its own stretch; a stale hit marks nothing | `FeelTimelineTest`: "a spotter hit with no stretch of its own…" and "a spotter hit just after its stretch's transcript…" | both failed | passed |
| 3 | The contract matches the split behaviour | The `docs/contract/v0.md` diff, plus the timeline "a split marker whose first word went with a sent turn…" | Not red: it pins behaviour that is already correct | passed |
| 4 | Trimming keeps the playing reply (the first line) | `CallFeedbackTest`: "a marker trimmed to fit keeps the reply…" and "a marker over 60 lines keeps the reply…" | both failed | passed |
| 5 | A duplicate's 200 is documented | the contract line under `POST /cockpit/v0/feedback` | not applicable | done |

Runs on the final code:

| Run | Result |
|---|---|
| `:call:test :speech:test :app:testDebugUnitTest --rerun-tasks` | 590 tests, 0 failed (108, 12, 470); `tests-final.log` |
| `assembleDebug` | built |
| `plugin/test.sh` on the Mac | 353 passed, 1 skipped. No plugin code changed. |

## Round 2 (PR #35 review 6323518951)

The new tests on `1dd4cc1`, before the fix: `red/round2-before-fix.txt`. All 6 failed for the stated reason:
- "car yesterday" was eaten;
- "Cockpit" was left behind;
- "putting" was left for the bot;
- a junk mark was made at 3.2 s.

| Fix | Test |
|---|---|
| Don't eat words about a radio: the unpunctuated case counts only at a clause end; kinds of radio ("car", "talk", "FM"…); a comma after "radio" needs one before it; a lead-in inside a noun phrase | `FeltOffTest`: "words said to the bot about a radio are never eaten" (13 phrases) and "an unpunctuated marker after other words counts only where its clause ends"; `FeelTimelineTest`: "words about a car radio reach the bot whole" |
| "Cockpit Radio" is the app's name, and marks | `FeltOffTest`: "Cockpit Radio is the app's own name…" |
| A word boundary after "off" | `FeltOffTest`: "\"off-putting\" is not \"off\"" (strip and split) |
| A spotter hit heard while a newer stretch is under way waits for that stretch | `FeelTimelineTest`: "a spotter hit heard in a newer stretch waits…" (Sonnet's timing, my own test) |

Final runs: `:call:test :speech:test :app:testDebugUnitTest --rerun-tasks` gave 596 tests, 0 failed (114, 12, 470). `assembleDebug` built. Round 3 turned the probe table into a committed test (`FeltOffTest`, "each phrase marks, or reaches the bot whole").

## Round 3 (PR #35 review 6324656717)

"radio" now starts a marker only at a clause start: the start of the stretch, straight after `. ! ? … , ; :`, or after lead-ins that themselves start one. The "thing" and "kind" word lists are gone, because the rule covers them. The committed table test in `FeltOffTest` lists 49 phrases, each with what reaches the bot and whether it marks.

**Red on round 2's rule** (`red/round3-before-fix.txt`):
- the three eaten cases ("I returned the old", "I love", "I bought a cheap");
- the three unpunctuated forms round 2 marked and this rule leaves whole;
- the new timeline "\"radio that felt off\" straight after another word reaches the bot whole".

That timeline replaces round 1's "an unpunctuated marker at the end of a turn comes off it", whose expectation this rule reverses.

**Final runs** (code merged with `origin/main` at `9fd40d9`):
- `:call:test :speech:test :app:testDebugUnitTest`: 722 tests, 0 failed (150, 15, 557).
- `assembleDebug`: built.

## Not run

- **Device check:** not run: no ADB (phone off Wi-Fi). Recipe B in `docs/proof/T-214/README.md`, with these WAVs (Kokoro voices, `proof_audio`):
  - "Okay, Radio, that felt off.";
  - "Hey Radio, that felt off. Add bread to my list.";
  - "I heard it on the radio, that felt off."

  Expect one mark for each of the first two, and nothing but "Add bread to my list" reaching the bot. The third should reach the bot whole, with no mark.
