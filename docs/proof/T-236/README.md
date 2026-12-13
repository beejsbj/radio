# T-236 proof

| Criterion | Result | Evidence |
| --- | --- | --- |
| 1. cockpit toolsets equal telegram's for every profile; script red before, green after | **passed** (against live configs; not yet through the merged, deployed plugin) | `parity-red-main-4ea73ca.txt` (0/9 match, exit 1), `parity-green-branch.txt` (9/9 match, exit 0). Plugin tests: `plugin-tests-red-main-adapter.txt` (6 failed, for the stated reason: a named bot's cockpit toolsets are only `hermes-cockpit`), `plugin-tests-green.txt` (68 passed) |
| 2. Otto over Radio lists the terminal | **passed while the branch plugin was live**, then rolled back | `otto-tools-live.txt` (before: no terminal; with branch plugin: `mcp__terminal` and 16 more; after rollback: none) |
| 3. A command needing approval is not run without approval | **failed live; the terminal is not left on** | `approval-probe-gate.txt` (7/7, manual mode), `approval-mode-check-otto.txt` (profile runs `smart`; guardian consulted first), `approval-probe-live-otto.txt` (the probe's directory was gone ~10 s after the request, nothing asked, nothing pending) |
| 4. Gateway restarted only through `plugin/restart-gateway.sh`, every restart logged | **passed** (2 restarts) | `gateway-restarts-T-236.txt` |

`approval-probe-live-otto.txt` also shows `/deny` and `/approve` over Radio answering "No pending
command", so the typed-answer path was not exercised: nothing was asked.
