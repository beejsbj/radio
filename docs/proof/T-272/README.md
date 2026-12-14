# T-272 proof: the updater says an install was cancelled, and explains Play Protect once

Mac lane, one build at a time. `summary.txt` has the red and green results (raw logs trimmed).

| Criterion | Proof | Result |
|---|---|---|
| An install the user or Play Protect declined says so ("Install cancelled. Tap Try again to install it."), distinct from a timeout | `UpdaterTest` "an install that was aborted says it was cancelled…" (a `STATUS_FAILURE_ABORTED` result through `installFailure`; message, not `TimedOut`, the build's details are kept, the download is deleted and redone, so Try again is one tap) | red on main's message, green now |
| The banner explains the Play Protect step in one line, the first time | `UpdaterTest` "the first install says Android may ask to scan the app, and later installs don't"; `UpdateBannerTest` (the exact line appears with the hint, and not without it) | red (hint stubbed), green now |
| `proof: human` on the next update | not run: needs Burooj | recipe: on the next in-app update of a debug build, the banner under "Installing update" ends with "Android may ask to scan the app. Choose Install without scanning." If Play Protect's scan screen shows, choose "Don't install app" on a later try: the banner should say "Install cancelled. Tap Try again to install it.", and the next update should not repeat the hint |
