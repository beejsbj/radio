# T-235 review fixes: red first

New tests written before the fixes, run against the old behaviour (the new API surface stubbed, so the
tests compile and fail on behaviour, not on a missing symbol): `radio-mac-gradle … :app:testDebugUnitTest`
on d5adc71 + stubs: **117 tests, 15 failed**, every one a new test:

```
UpdateBannerTest > while Android waits for confirmation, the banner can show it again or cancel FAILED
InstallFailureTest > a session that can't be started is said in words, never as a server error FAILED
InstallWaitTest > a closed channel is a failure, not a hang FAILED
InstallWaitTest > no answer at all from Android ends in a failure with Try again, not a hang FAILED
InstallWaitTest > a confirmation Burooj walks away from times out too, with a longer limit FAILED
Sha256Test > copying hashes exactly the bytes that were written FAILED
Sha256Test > an empty file has the empty digest FAILED
UpdateSourceTest > a server that keeps sending is cut off just past the published size FAILED
UpdateSourceTest > a reply missing a field is a plain error naming the field FAILED
UpdaterTest > cancelling while Android waits for Burooj's confirmation stops the install and says nothing is wrong FAILED
UpdaterTest > install sessions left behind by an earlier run are abandoned when the updater starts FAILED
UpdaterTest > Try again looks at what is published now, not at the build that failed FAILED
UpdaterTest > a download bigger than the published size is refused as too big FAILED
UpdaterTest > the check at open does not wipe the Radio updated banner FAILED
UpdaterTest > Try again with nothing newer anymore says so instead of reinstalling FAILED
117 tests completed, 15 failed
```

Plugin (`plugin/test.sh`, before the fix): 6 failed, 10 passed in `test_app_builds.py` (the same-versionCode republish
swap, the two renamed-file tests, and the three publish-script refusals: package, signer, no apksigner).

`app/test-git-version.sh`: the script didn't exist: 11 of 11 checks failed.
