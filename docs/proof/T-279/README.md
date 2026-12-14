# T-279: RadioGraphOpenTest raced the start-up attachment sweep

**Cause.** T-251 made `RadioGraph.build` start a sweep (`graph.scope.launch { files.sweep(store.heldAttachmentPaths()) }`) that opens `radio.db` on an IO thread. `RadioGraphOpenTest` asked "does `radio.db` exist right after the build?", so it lost whenever the sweep ran first (CI run 49333159697; 1 in 611).

**Product side: no race.** The store opens the database inside a `lazy` that only publishes the handle after `createTables` and `migrate` finish, and every read and write holds the store's one lock on its own worker. The sweep and any other caller therefore wait for a whole open, and nothing opens it on the main thread. The test was the only thing wrong.

**Fix.** `RadioGraph.build` takes the database opener and the scope as parameters (defaults unchanged). The test records the thread of every open and holds the sweep back with a gate, so it asks what T-229 meant: the database is not opened on the thread that builds the graph.

| Proof | Evidence |
|---|---|
| Old assertion fails when the sweep goes first (deterministic red) | `red-old-assertion-sweep-first.txt` |
| New tests fail if `build()` opens on the caller's thread (regression on purpose) | `red-regression-build-opens-on-caller.txt` |
| New tests pass 50 times each in one JVM, 0 failures | `after-new-tests-loop-50.txt` |
| The old test body, looped 50 times with no forcing, did not fail: the flake is rare, so the forced run is the reproduction | `before-old-test-loop-50.txt` |

The 50-run loop and the forced red used temporary test classes that are not committed.

**Full lane** (Mac lane, this branch merged with origin/main at the public cut, head b687e6ed, `:app:testDebugUnitTest :call:test :speech:testDebugUnitTest`): BUILD SUCCESSFUL. app 649 tests, call 161, speech 17; 0 failures, 0 skipped. `RadioGraphOpenTest` plus the attachment tests also passed on their own at that head.
