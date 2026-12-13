# T-211 review fixes: proof

The review findings on PR #5 were fixed on top of `main` (`228a5ed`, T-207). All runs below are on
bjslab through `cockpit resources run`, on a clone of the code at `109c504`; every later commit
only adds proof logs and docs, plus a two-line `chmod` in `app/proof/push-models.sh`.

| Proof | Result | Log |
|---|---|---|
| New call-engine timelines against the old engine (red first) | 14 run, 8 failed, each on the finding it covers | `red.log` |
| `ModelResumeTest` against the old `ModelManager` (red first) | 3 run, 2 failed: no `Range` resume; markers missing at the first request | `red-speech.log` |
| `CallServiceTest` before the service fix (red first) | 2 failed: a stray Talk or End leaves the service running | `green1.log` |
| Unit tests at `109c504`: speech, call engine, app | 3 + 14 + 32 run, 0 failed, 0 skipped | `final-tests.log`, `final-test-counts.txt` |
| `assembleDebug` at `109c504` | Built; APK sha256 `22d1dde0f32d4a2bd2b4678608405672d969516dc52643527fdaf15d8796e433` | `final-assemble.log` |
| Switch-off check (`app/proof/call-switch-off-check.py`) | Passed: each of four breaks goes red, including the review's `val inWindow = true`; green again when restored | `final-switchoff.log` |
| Plugin tests (`plugin/test.sh`) | 31 passed | `final-plugin.log` |
| PolyForm / OpenBot / Vox grep (ADR 0003) | Passed | `polyform-grep.log` |
| Locked-phone call with the `109c504` APK, from the committed script | Foreground service while locked; no audio stored; phone left locked and dozing; models untouched at 333,783 KB | `call-locked-proof-3.log` |
| Speech models pushed to the phone | 29 files, 330,228,268 bytes, all sizes matched | `models-pushed.md`, `push-models.log` |

## Not run

- **Hearing Otto's answer** (the heard-answer half of criterion 3). It needs Burooj. Morning
  checklist: open Radio, start a call with Otto, hold Talk and ask "what time is it", release, lock
  the phone, and listen for Otto's answer. On mobile data the call should not ask to download: the
  models are already on the phone.
