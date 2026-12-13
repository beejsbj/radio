# T-235 proof: the in-app updater

Code under test: see the head SHA in the PR. The review fixes (versionCode, banner, session wedge and hygiene, size cap, plain errors, publish checks, atomic republish, Try again, streaming hash) are covered by `review-fixes-red.md` (red first) and `review-fixes-green.md`.

| Criterion | Result |
|---|---|
| Plugin routes need the device key, and serve the latest build's metadata and bytes | **passed.** `plugin/cockpit/tests/test_app_builds.py` (12 tests): both routes 401 without a valid key (none, wrong, no `Bearer`); `latest` returns the recorded metadata (`contract/fixtures/v0/app-latest.json`); `apk` returns the published bytes with the APK content type; nothing published, or an APK missing or the wrong size, is 404 `no_app_build`; `publish` refuses to go backwards or to publish an APK built from another commit; `publish-app.sh` reads versionCode/versionName from the APK and the SHA from `HEAD`. **Red first:** before `appbuild.py` and the routes existed, the file failed at collection (`ImportError: cannot import name 'appbuild'`); then green. Whole suite: `plugin-tests.txt`. |
| The app refuses an APK whose sha256 doesn't match, and offers no update when versionCode isn't newer | **passed.** `UpdaterTest` and friends (22 tests, `app-tests-green.md`; the whole app suite is 99 tests, 0 failed, on the Mac). **Red first** (`app-tests-red.md`): with the size/sha256 check removed and `>` weakened to `>=`, four tests fail for exactly those reasons (a tampered APK reaches Android's installer; a wrong-size APK does too; the same versionCode is offered, twice) and the other 18 pass. |
| End to end on the S23+: N updates itself to N+1, keeping the models and the device key | **not run: the phone is hands-off.** The orchestrator stopped all phone driving until Burooj says it is free (the remote-control service had leaked sessions and answered 503 from about 17:13Z; its stray taps had landed in apps Burooj was using), and ADB is unreachable. Recipe below; the builds are staged and nothing was sent to the phone. |
| Deploying main publishes the APK | **not run: needs the next merge.** The deploy step is in `docs/dev.md` ("Publishing the app build"); the check is `GET /cockpit/v0/app/latest` showing the merge SHA. |

## Builds for the phone proof

`radio-mac-gradle … assembleDebug -Pcockpit.versionCode=N -Pcockpit.sha=2bdd999`, signed with the shared debug key (digest `8063da54…98ca` on all three):

| Build | versionCode | backend | Purpose |
|---|---|---|---|
| N | 2 | `http://<bjslab tailnet address>:8650/cockpit/v0` | installed first, through Android's own installer |
| N+1 | 3 | same | published to the proof instance; the in-app update target |
| N+2 | 4 | the live backend (`:8643`) | a last in-app update, so the phone ends on a build that talks to the real backend |

The versionCodes are 2, 3 and 4 on purpose, below anything main will build (main is at 8 commits), so main's later builds are still offered as updates. Android won't install a lower versionCode over a higher one, so main's old build (versionCode 1) cannot be put back afterwards; ending on N+2 replaces it.

## The phone recipe (for whoever runs it once Burooj says the phone is free; hold `phone.lock` throughout; never open the notification shade)

Build N, N+1 and N+2 again from this branch's head (`app/git-version.sh` now numbers a branch build at main's count, so pass `-Pcockpit.versionCode=` to choose test numbers above the installed one). The builds listed above were made at `2bdd999` with the old numbering, and are not on the phone.

1. **Stage** (bjslab): `~/.hermes/hermes-agent/venv/bin/python plugin/proof/serve-app-builds.py --host <bjslab tailnet address> --port 8650 --app-dir ~/.cache/cockpit-radio/t235-app` (the dir holds `latest.json` + `radio-3.apk`, published with `COCKPIT_APP_DIR=… plugin/publish-app.sh radio-3.apk "summary"`). It reads the live device keys and writes nothing.
2. **Serve N once:** `app/proof/serve-apk-once.py radio-2.apk --host <bjslab tailnet address> --port 8651` prints a random-path URL.
3. **Before:** MCP `android_list_apps` (name_query `Radio`) → `version_code 1`. Read media volume; leave it. Screenshot Radio's App info (version).
4. **Get N on:** MCP `android_download_from_url` (location `builtin:downloads`, path `radio-2.apk`, the URL above); open the file with Android's installer, tap **Update**. Any app granted "Install unknown apps" for this step is switched back off afterwards and logged in `phone-settings.log`.
5. **N running:** `android_open_app dev.burooj.cockpitradio`; `android_list_apps` → `version_code 2`, name `0.1.2+2bdd999`. Radio's bot list loads from the proof instance and, on open, shows **Update available (2bdd999)**. Screenshot.
6. **Update in-app:** tap **Update now**. First time: Radio says "Allow Radio to install updates" → **Open settings** → switch on "Allow from this source" → back. The update carries on by itself: "Downloading update…", "Installing update…" (or Android's Update confirmation if it still asks). Log "Install unknown apps for Radio: on" in `phone-settings.log` (it stays on: it is the feature).
7. **After:** reopen Radio; the banner says "Radio updated · Now on 0.1.3+2bdd999"; `android_list_apps` → `version_code 3`. Check the models and key survived: the bot list still loads with the stored key (no provisioning), and a call screen finds the models without downloading (`files/models` untouched).
8. **N+2:** publish `radio-4.apk` the same way, update again from the menu (⋮ → Check for updates), end on `version_code 4`.
9. **Clean up:** stop the proof instance and the one-shot server; delete the downloaded APK from Downloads; confirm no other app still has "Install unknown apps".
