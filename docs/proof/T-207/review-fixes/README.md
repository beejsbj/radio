# PR #3 review fixes: proof

The fixes for the two reviews of PR #3 (Gemini: code; Sonnet: proofs), checked on bjslab on 2026-12-13. The series is `0caa954..02c2e02`, on top of `2a079ec`.

| File | What it shows |
|---|---|
| `plugin-red.txt` | The 5 new plugin tests, failing on the old plugin code, each for its finding's reason. |
| `app-red.txt` | The new app tests against the old behaviour behind the new API shapes: 14 of 26 failing, each for its finding's reason. |
| `app-switch-off.txt` | `app/proof/switch-off-check.py`: breaking the `message.delta` mapping, or making the reducer add a bubble per partial, turns each break's 4 named tests red, including the Compose screen test. The suite has 27 passing before and after. |
| `cold-build.txt` | A fresh clone at `02c2e02` in the 2 GiB slot: plugin 26 passed, app 27 passed, APK built, with a peak of 1.85 GB. The Gradle daemon ran with the project's `-Xmx768m`, not bjslab's `-Xmx2g`. |
| `per-commit.txt` | Each commit of the series built and tested on its own, and the plugin mutation check on the head. |
| `uninstall-on-config-copy.txt` | `uninstall.sh`'s route removal on a copy of the live config: all 8 `cockpit-*` routes go, and nothing else was there. |
| `access-check.txt` | Against the live plugin: no key, a malformed header, a bogus key, and a revoked throwaway key all get 401. Loopback gets no answer, and the only listener is `<bjslab tailnet address>:8643`. Hermes Agent's core is clean. |

## Criterion 3, strengthened without the phone

- `contract/fixtures/v0/captured-otto-count-to-twenty.sse` is Otto's real stream from the live plugin: "count from one to twenty in words, one per line" arrived as six growing partials and then `message.completed`. It was captured with a throwaway key, `capture-t207`, which was revoked at once.
- The app's `TranscriptTest` feeds that stream through the client's own parser, codec and reducer. The one reply grows across at least three partials, each extending the last, before it completes.
- `ConversationScreenTest` draws the real conversation screen with Compose under Robolectric (API 34) and feeds it the captured stream one event at a time. After each partial, exactly one bubble shows it with the streaming dot, and the previous partial's text is gone. At the end, one bubble holds all twenty words.
- **The device recording was not run: the phone is locked, and that needs Burooj.** With the phone unlocked, run this from bjslab:
  `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/phone-proof.sh OUT "count from one to twenty in words, one per line" otto-longer-reply-streams`
  The APK on the phone is the old one (built from `2a079ec`'s sources). Install this branch's APK first (`app/install-on-phone.sh`, no key file) if the recording should show the fixed app.

## Not run

- On the phone: the recording, backgrounding the app with a stream open, and the provisioning path. The phone is locked.
- The plugin fixes on the live gateway: the installed plugin is still `8dcb0e1`, and the merge deploys `main`. That includes closing a revoked key's open streams, which only the tests show.
- `plugin/uninstall.sh` on the live config. Its test runs it on a throwaway copy, with a stub `hermes`.
