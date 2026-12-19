# T-311 · round 9

All inputs are synthetic. The phone, the live gateway and deployment were outside this run.

## Reproduce the red case

Commit `26f20dd2` adds only the 82 distinct false Long examples quoted in the blockers of
[Sonnet](https://github.com/beejsbj/radio/pull/44#pullrequestreview-6358969980) and
[Opus](https://github.com/beejsbj/radio/pull/44#pullrequestreview-6358994847).
The parent is `e0904d4e`. On that test commit, the following command ran 634 rows.
All 82 new ones failed with expected Usual, actual Long. All 552 earlier rows passed.

```sh
~/.local/bin/radio-mac-gradle "$PWD" :call:test --tests '*ReplyLengthRulesTest' --rerun-tasks
```

## What the rule admits

Long requires the complete turn to match a request. The only open slot is one topic word after
“the”, “my” or “our”. A comma can be a pause. Quotation marks and internal sentence breaks remain.
The alternatives bind a manner to an explanation or walkthrough, or ask for detail, reasoning or a
named length. A recipient must be “me” or “us” where the form takes one.

The previous veto words and stems now live in tests only. The earlier clause checks still decide
whether “briefly” conflicts with a depth cue. Removing them would change Short. The old and new
rules agree on which of all 775 rows are Short (122). Of the original 552 rows, 16 went from Long
to Usual. Those include reported asks, context plus a direct ask and “explain it in detail and text
it to me”. The missing tag leaves T-360’s usual note in place, which can still go long.

This is a limit on form. The same words can have another meaning, such as “give me the full
version” about software, or an unmarked quotation that speech to text renders as a direct request.
There is no test of model obedience or of the delay from switching channel prompts.

## Attack the rule

`ReplyLengthNeverLongTest` checks the number of distinct turns within each new group.
Counts below are evaluations. Separate groups may overlap.

| New group | Turns | Long |
|---|---:|---:|
| Plans, statements and reports, with four kinds of pause | 1,232 | 0 |
| Questions about other subjects | 1,188 | 0 |
| Past questions with pronouns | 132 | 0 |
| Status and notifications | 2,160 | 0 |
| Actions and other senses | 432 | 0 |
| Other recipients, with and without pauses | 2,400 | 0 |
| Written delivery after the request | 6,336 | 0 |
| Written delivery before it | 1,056 | 0 |
| Brevity in other words | 1,408 | 0 |
| Retractions | 704 | 0 |
| Refusals in other words | 528 | 0 |
| Five quotation styles | 110 | 0 |
| Literal tasks, titles and content | 704 | 0 |
| Conditions and future instructions before the request | 528 | 0 |
| Deferrals and conditions after it | 528 | 0 |
| **New negative cases** | **19,446** | **0** |
| **Positive controls, 22 direct requests with six openers** | **132** | **132** |

The earlier negative groups still run against genuine positive controls. None was Long.
The 22 asks cross 47 refusals (4,136), 76 brevity cues (6,688) and both (943,008).
The remaining groups cover open vocabulary (115,558), unasked depth cues (2,552),
named lengths requested in text (54) and prior review examples (94). Across rounds,
1,091,536 negative evaluations gave zero Long.

## Mutations and suites

From the repository root on the Mac, with Java 17 and the repository’s Kotlin in the Gradle cache:

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
python3 -B docs/proof/T-311/round9-mutations.py
python3 docs/proof/T-311/sweep.py
~/.local/bin/radio-mac-gradle "$PWD" :call:test :app:testDebugUnitTest --continue --rerun-tasks
plugin/test.sh -rs
```

All 17 grammar and precedence mutations were caught. The first run missed an arbitrary recipient
after “tell”. The table now includes “tell Sam everything about it”. The sweep removes each list
entry individually, including each complete request alternative. It caught 162 of 162 deletions
(`sweep.txt`). An earlier pass missed 110 entries because they now only affect Short and mixed asks.
Paired “briefly” cases exercise those decisions.

To repeat the two plugin mutations, remove `+ _SPOKEN_FOLLOW_UP` from just the Long assignment,
then just the Short assignment, restoring the original between runs. Run
`plugin/test.sh cockpit/tests/test_spoken_style_note.py -k offers_to_post` each time.
The run here removed “offer to post it in the chat” from each constant in memory at pytest collection.
Each lost offer failed both spoken kinds, with the other four cases passing.
The usual note was also compared directly against `7cf1d9ee` and all 502 bytes matched.

The final `:call` run passed 1,292 tests (775 table, 17 generated-suite and 7 timeline tests
among them). The app passed 1,333. Both had zero failures, errors or skips. Gradle executed
all 58 tasks. Only XML results newer than this run’s start marker were counted (34 call and
184 app files). The plugin suite with Hermes Agent passed 750, with one skip for the absent
Otto profile plugin. The Android sources were unchanged by the plugin-only merge of `c7f086fc`.
