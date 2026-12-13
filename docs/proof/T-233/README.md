# T-233 proof: one debug key on every host, kept outside the repo

Commit under test: the head of this PR. The key is `~/.cockpit-radio/debug.keystore` (PKCS12, alias `androiddebugkey`); it is not in git.

| Check | Result |
|---|---|
| Mac build (`radio-mac-gradle … assembleDebug`, key copied from bjslab) | built in 49 s. `apksigner verify --print-certs`: `Signer #1 certificate SHA-256 digest: 8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca` |
| That APK against the bjslab-built main `4ea73ca` APK (same source, built on bjslab with its own `~/.android/debug.keystore`) | file sha256 `e14a8a778444dec83d94e660479058ad7f7e869bfe65597057bad808bc7a5dc0` for both: byte-identical |
| Missing key fails in plain words | `./gradlew validateSigningDebug -Pradio.debugKeystore=/nonexistent/key` exits 1: "No debug signing key at /nonexistent/key. Radio's debug builds all use one key kept outside the repo. Copy it from bjslab: …" (`2-missing.log`) |
| A tracked key refuses the build | with `zz-test.keystore` force-added to the index, `./gradlew checkNoTrackedKeys` exits 1: "Git tracks a signing key: zz-test.keystore. Remove it with `git rm --cached`…"; after removing it the same task exits 0 (`3-tracked.log`, `4-clean.log`) |
| No key in this branch's history | `git log origin/main..HEAD --name-only \| grep -Ei 'keystore\|\.jks\|\.pkcs12'` lists only the guard (`.gitignore`) and `build.gradle.kts` in the diff, no key file; `git rev-list origin/main..HEAD \| xargs -I{} git ls-tree -r {} \| grep -i 'debug.pkcs12\|debug.keystore'` prints nothing |
| Daytona build from a clean clone, no hand edit, key uploaded with the job | see the PR |
