# T-235 review fixes: green

On the final code, `b507f40` (the merge of `origin/main` `c472582` into the branch; later commits only edit these notes),
Mac lane, `radio-mac-gradle … testDebugUnitTest :call:test :speech:test assembleDebug`, exit 0, BUILD SUCCESSFUL, built with the key at
`~/.cockpit-radio/debug.keystore` (outside the repo):

| module | tests | skipped | failed |
|---|---|---|---|
| app | 174 | 0 | 0 |
| call | 14 | 0 | 0 |
| speech | 12 | 0 | 0 |

(App was 117 on the branch before main's later work (T-236, T-238) was merged in. An earlier note here said "99 tests";
the reviewers counted 96 at `d5adc71`. The 99 was a miscount of an earlier run.)

The debug APK reads `versionCode='12' versionName='0.1.12+b507f40'` (`aapt2 dump badging`): main's commit count where the
branch left main (Opus measured the branch's own 16 at `d5adc71`, against main's 8). `apksigner verify --print-certs`:
SHA-256 digest `8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca`, the shared debug key.

`plugin/test.sh`: 94 passed, 1 skipped in 8.81s. `app/test-git-version.sh`: all passed.

Key check before pushing: `git log origin/main..HEAD --name-only | grep -Ei 'keystore|\.jks|\.pkcs12|\.pfx|\.p12|\.pem|\.bks'`
and `git rev-list origin/main..HEAD | xargs -I{} git ls-tree -r {} | grep -i 'debug.pkcs12\|debug.keystore'` both print nothing; neither
`133fd58` nor `a2084e6` (the old key commits of #14) is in this branch's history; `git ls-files` lists no key file.
