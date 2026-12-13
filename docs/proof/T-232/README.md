# T-232 proof record

History keeps a message's `kind`; a duplicate send echoes the original's `kind`.

Every plugin run below was on bjslab through the `local-small` queue, in the clone
`/mnt/server-ssd/BJsWorkspace/scratch/cockpit-radio-t232`, at the commit named.

## Commits

| Commit | What |
|---|---|
| `bdd2192` | base, `origin/main` |
| `32ec8b9` | the three red tests, no implementation |
| `560c4cf` | the implementation, contract doc, ADR 0004, fixtures, mutation entries |
| `efe4639` | the final fix: the concurrency helper wraps the renamed `user_message` |

## Criteria

| Criterion | Proof | Result | Evidence |
|---|---|---|---|
| `history.db` stores `kind`; migration keeps existing rows as plain messages; history pages return `kind` | `test_a_t210_database_is_migrated_in_place_and_its_rows_read_back_as_plain_messages` (T-210 DDL built in the test; migrates on a second start too; row count 2 before and after); `test_history_pages_return_each_messages_kind_as_the_stream_sends_it` (survives a restart) | **passed** on `efe4639`. Red on `32ec8b9`: "history.db has no kind column after a start" and `KeyError: 'kind'`. | `plugin-tests-red-32ec8b9.txt`, `plugin-tests-final-efe4639.txt` |
| A duplicate send echoes the original's `kind` | `test_a_duplicate_echoes_the_originals_kind_not_the_retrys` (both directions: voice original with text retry, and text original with voice retry; each message reaches the bot once) | **passed** on `efe4639`. Red on `32ec8b9`: `'text' == 'voice_turn'`, the retry's kind echoed. | same |
| The contract doc and ADR 0004 match; the contract fixture test | The fixture tests (`check_fixture`) compare the history pages and duplicate response against `contract/fixtures/v0/`, which gained `"kind": "text"`. The doc and ADR wording is in `560c4cf`; it was read against the code, not tested. | fixtures **passed** on `efe4639`. Doc match: read, not tested. | `plugin-tests-final-efe4639.txt` |
| Deployed: the live `history.db` is migrated in place, rows counted before and after | Not this change's proof: the merge subagent deploys `main` and counts rows. Not run here; the live database was not touched. | **not run** (by design) | — |

## Mutation check

`plugin/proof/mutation-check.py` on `efe4639`: baseline 61 passed; each of the 20 mutations turns its named tests red (the four new ones are the migration skipped, history reporting every kind as `text`, a voice turn stored without its kind, and a duplicate echoing the retry's kind); restored run 61 passed. Result: **passed**.

## Runs that did not pass, and why they are kept

- `plugin-tests-560c4cf-stale-helper-failed.txt`: 3 failed, all `AttributeError: 'MessageLog' object has no attribute 'user_text'`. The concurrency helper `_slow_log_reads` still wrapped the old name after the rename to `user_message`. Fixed in `efe4639`; no assertion changed.
- `mutation-check-560c4cf-stale-helper-invalid.txt`: the mutation check run on `560c4cf`, whose baseline was red for the same reason. Its mutation results are not meaningful and are kept only for the record.

## Not run

- App unit tests: the app is unchanged. Its codec ignores unknown fields (`ignoreUnknownKeys = true`), so the extra `kind` in the shared fixtures is ignored there. Not run.
- The S23+ phone: not touched.
- The live gateway and the live `history.db`: not touched, per the ticket.
