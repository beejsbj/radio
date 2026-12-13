# T-210: proof for the PR #4 review fixes

Code under test: `e81fb43` (rebased onto `main` after #3 merged as `228a5ed`); later commits change only docs and the switch-off script. Everything ran on bjslab through `cockpit resources run --profile local-small`, except the red run of the plugin tests (on the Mac, same Hermes Agent venv, same command, because the queue was busy); the green plugin run and every mutation are through the queue.

| Proof | Result | Evidence |
|---|---|---|
| Plugin tests with Hermes Agent, then the mutation check (13 breaks) | **Passed**: 48 passed; every break turned its named test red | `plugin-final-run-and-mutations.txt` |
| New plugin tests red before the fixes | 8 failed for behavioural reasons, 40 passed | `plugin-red.txt` |
| New app tests red before the fixes (`9883adf`-era tests, no fixes) | 14 new tests failed for behavioural reasons (the quiet-stream pair, and the malformed-frame #3 test, were not among the new failures; see below) | `app-red.txt` |
| App unit tests | **Passed** (60 of 60 on the identical pre-rebase code; BUILD SUCCESSFUL after it) | `app-final-run.txt` |
| `assembleDebug`, a separate job | **Passed** | `app-final-run.txt` |
| App switch-off check (15 breaks, three batches and a re-run of two whose expected lists were corrected) | **Passed**: each break turns its named tests red; baseline and restored runs green | `app-switch-off.txt` |
| S23+ proofs 1b and 2b | **Not run: phone locked, needs Burooj** | `../phone-recipe.md`, now says to run with the phone unlocked and Radio open |

Green on arrival, on purpose: the two quiet-stream tests (`a quiet bot shows as connected…`, `after a backend restart with nothing to replay…`). #3's `StreamOpened` already fixed that finding; the tests pin it, and a break (the sync ignoring `StreamOpened`) turns both red.

The switch-off check's first pass listed two tests too many (the screen test no longer runs the reducer, and the stream cursor also protects the reopen test). The script was corrected, not the code: `app-switch-off.txt` shows both runs.

Not exercised: the new Android-side code paths on a real phone (migration of an existing `radio.db`, the cursor columns); the JVM tests run the same SQL on sqlite-jdbc, and `ConversationScreenTest` runs the store on Android's SQLite under Robolectric.
