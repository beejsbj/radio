# T-274: the repository's private values become machine-local settings

What this change proves, each red first:

- **`tools/local-config.sh`** reads a setting from `~/.cockpit-radio/local.properties` (or `COCKPIT_RADIO_CONFIG`) and fails loudly, naming the key and the file, when the file, key or value is missing. Before the tool existed, all 9 cases failed. `local-config-green.txt` shows them passing. Run: `tools/test-local-config.sh`.
- **`plugin/publish-app.sh` refuses an APK that can't reach its backend.** That covers the placeholder URL, no URL in the APK, a URL other than this machine's `cockpit.backendUrl`, and a machine with no such setting. `publish-check-red.txt` shows the 4 new tests failing against the old script. All 21 tests in `test_app_builds.py` pass after the change. Run: `plugin/test.sh cockpit/tests/test_app_builds.py`.
- **`plugin/install.sh` listens on the host of `cockpit.backendUrl`, writes the ntfy secret's id from the settings, and refuses without them.** `install-settings-red.txt` shows the 2 new tests failing against the old script. After the change, `test_scripts.py`, `test_app_builds.py` and `test_push.py` pass: 76 tests.
- **The app build:** `assembleDebug` on the Mac lane, with the Mac's settings file. The APK's `assets/cockpit-backend-url.txt` and the generated `network_security_config.xml` carry the configured host. See `apk-check.txt`.

Nothing here contains the real address, serial or ids: the outputs show test addresses (192.0.2.10, 198.51.100.7) and counts.
