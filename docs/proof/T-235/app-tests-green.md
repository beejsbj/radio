# Green run: the same tests on the real updater

`radio-mac-gradle … testDebugUnitTest` (all modules): exit 0, 99 tests, 0 failures, 0 skipped. The updater tests:

```
pass  UpdateBannerTest | waiting for permission sends Burooj to Android's setting
pass  UpdateBannerTest | an available build shows its short sha and installs on one tap
pass  UpdateBannerTest | nothing is drawn while the updater has nothing to say
pass  UpdateBannerTest | a failure says what happened and offers to try again
pass  InstallFailureTest | each refusal says what happened and what to do, with Android's own words kept
pass  InstallFailureTest | success is not a failure
pass  UpdateSourceTest | a refused key stays an error
pass  UpdateSourceTest | reads the latest build the plugin recorded, with the device key
pass  UpdateSourceTest | no published build is null, not an error
pass  UpdateSourceTest | downloads the apk bytes and reports progress
pass  UpdateSourceTest | a dropped connection mid-download is the network, not a corrupt file
pass  UpdaterTest | an unreachable backend is said plainly by a tap and silently at open
pass  UpdaterTest | a check offers a newer build and says nothing is new otherwise
pass  UpdaterTest | after a restart the updater says the update took, or forgets it didn't
pass  UpdaterTest | the verified download is what Android's installer receives
pass  UpdaterTest | without permission to install the update waits, and carries on once it is given
pass  UpdaterTest | an apk whose sha256 is not the published one is refused and never installed
pass  UpdaterTest | Android refusing the install is said in words and can be retried
pass  UpdaterTest | a refused key is said plainly
pass  UpdaterTest | only a greater version code is an update
pass  UpdaterTest | an apk of the wrong size is refused and never installed
pass  UpdaterTest | a full disk is said plainly
```
