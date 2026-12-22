# T-364: device-proof tooling follow-ups, proof

The non-blocking findings from #50's round-4 re-checks (Opus and Sonnet, both READY at fcac236) and Codex's thread on `bakeoff-locked-proof.sh:158`. Everything ran on the Mac, plus bjslab under `cockpit resources run`, with a stand-in `adb` and phone only. Nothing ran on the real phone.

| Item | What changed | Proof | Red before |
|---|---|---|---|
| 1. A second Ctrl-C during the cleanup | `finish` runs `stop_work` again at its end. A second signal can kill the shell of a bounded call (a `$(volume)`), but the call's `adb` ignores INT and outlives it. Its pid file is still in `BOUNDED_DIR`, so the second `stop_work` ends its tree | Bake-off case: INT to the group in the wait, then a second INT to the group while the cleanup's volume read-back hangs. Exit 130, nothing left running, nothing holding the lock | The read's `adb` and its child were left holding the lock |
| 2. `.pulled` while the benchmark may still write | **The app:** `VoiceBenchmarkService` checks for cancellation before each reply and each sample, so a stop ends the run at its next check, not after the round. A stop is recorded as `stopped`, not `failed`. The worker's last act is to write `files/bench/ended`, however it ended. **The script:** after the stop, the cleanup waits up to `BAKEOFF_STOP_WAIT_S` (30 s) for `ended`, and marks the copy fetched only if the worker had ended before the pull. A finished run allows three retries for `ended` before its pull. Otherwise the copy comes back unmarked, the log says so, and the next run keeps the folder | Bake-off cases: a worker that goes on writing after the stop; a stop that hangs mid-run; a worker that ends at the stop (still marked). `:app:compileDebugKotlin` builds | Both copies were marked fetched, and the next run cleared the folder |
| 3. The guard | Quoted pipelines accept a limited grep syntax with one pattern per stage. At least one stage counts or every alternative in that stage is a Radio name or a field allowed for the source. The audio probe's on-phone case and the crash filter have specific audited shapes. The guard also scans the shared phone checks | `test-phone-checks.sh` checks every rejected fixture by line number, accepts the narrow shapes and scans the checked-in proof scripts | The round-4 guard let all 7 first-round fixtures through. At `b41c6f66`, one Radio alternative also allowed unrelated notification text |
| 4. A stop during the run's own pull | `fetch_results` writes `OUT_DIR/PULL-CUT-OFF` before the pull and removes it when the pull ends. When a stop cuts the pull, the cleanup says where the results are and gives the command to fetch them. It doesn't pull again: the stop asked for an end | Bake-off case 16 (TERM, HUP to the group, INT to the group during a stalled pull) checks the marker and the command | No marker and no command, on all three |
| 5. The volume restore | When the first try doesn't put the volume back, the cleanup tries once more at its end and says which try worked | Bake-off case: the phone drops the cleanup's first volume set | The volume stayed at 0 |
| 6. A keep that can't move | When `mv files/bench files/bench-kept-<time>` fails, the run stops with exit 1 before it starts the benchmark, and gives the command to fetch the old results | Bake-off case: `files` made read-only, with an unfetched run in `files/bench` | The run wrote its samples into the old folder |
| 7. Wall-clock checks under load | A check that a run ended in time allows 40 s, and a hung run is killed at 60 s. A run that ends as it should takes about 5 to 15 s | The bake-off test | — (Sonnet saw 2 checks fail at load average 30) |
| 8. `flock -o` | Every script's usage line and `docs/dev.md`'s phone steps take the phone lock with `flock -o`, and `docs/dev.md` says why. Dated proof records and research notes are left as they ran | `git grep` finds no phone-lock line in `app/` or `docs/dev.md` without `-o` | — |

## Not changed

- **Opus 2b (bash 3.2 only):** a TERM to the whole group, with an `adb` that ignores TERM, during a stalled poll. The bounded call's shell dies, and its `adb` outlives it. Real `adb` honours TERM, and the runs are on bjslab's bash 5, where the same case is clean. Catching it would need the call's shell to outlive a TERM. Then a function with several `adb` calls could start a new one after `bounded` had collected the tree.
- **Sonnet 4:** an escaped grandchild that holds a `$(...)`'s capture pipe. Not tied to real `adb`: the server's own output is redirected once it is up, and the run starts the server itself first.
- **Opus's nit, a failed `.pulled` mark:** it now says "not marked fetched", and the next run keeps the folder.

## Not run

- The real phone: whether the worker stops within `BAKEOFF_STOP_WAIT_S` of a stop mid-synthesis. One reply's synthesis takes a few seconds on the S23+. A model download at a round's start isn't interrupted by the stop, so a stop there can outlast the wait. Then the copy comes back unmarked, which keeps too much rather than losing anything.
- The real synthesis cancellation path still has no unit test. The debug service test below uses an empty engine list and covers the marker failure and foreground cleanup.


## PR #62 review follow-up

| Finding | Synthetic proof |
|---|---|
| Quoted alternation and repeated grep expressions can pass an unfiltered read | Run `bash app/proof/test-phone-checks.sh`. The rejected fixtures include notification text, wildcard alternatives, mixed `-e` and `--regexp`, cross-service fields and a case that echoes the dump. The allowed fixtures include two Radio alternatives and keyguard's grouped value. |
| A finished copy can miss `ended` | Run `bash app/proof/test-bakeoff-locked-proof.sh`, case 25. The stand-in publishes `ended` on the second check. The check must precede the pull, and the successful copy must be marked fetched. Both assertions failed at `b41c6f66`. |
| Merged stderr hides `KEEP_FAILED` | Case 24 merges the failed move's stderr into stdout. The run must exit 1 before starting a benchmark and preserve the old samples. Four assertions failed at `b41c6f66`. |
| The stopped worker wait is configurable | Case 20 requires one initial check, two retries and return within 30 seconds including setup and cleanup. |
| A marker write fails before service cleanup | Run `app/build.sh :app:testDebugUnitTest --tests '*VoiceBenchmarkServiceTest'`. A directory at the marker path forces a write failure. The foreground notification must be removed and the service must stop. |
