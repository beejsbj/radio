# Red run: the updater with its checks removed

Run on Daytona against a copy of the updater with two deliberate mutations: `verify()` returns null (no size or sha256 check) and `offeredUpdate` uses `>=` instead of `>`. The tests that guard those rules fail, for the stated reasons; the rest pass.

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
FAIL  UpdaterTest | a check offers a newer build and says nothing is new otherwise
      java.lang.AssertionError: expected:<UpToDate(versionName=0.1.12+0000000, nothingPublished=false)> but was:<Available(build=AppBuild(versionC
pass  UpdaterTest | after a restart the updater says the update took, or forgets it didn't
pass  UpdaterTest | the verified download is what Android's installer receives
pass  UpdaterTest | without permission to install the update waits, and carries on once it is given
FAIL  UpdaterTest | an apk whose sha256 is not the published one is refused and never installed
      java.lang.ClassCastException: class dev.burooj.cockpitradio.update.UpdateState$Updated cannot be cast to class dev.burooj.cockpitradio.updat
pass  UpdaterTest | Android refusing the install is said in words and can be retried
pass  UpdaterTest | a refused key is said plainly
FAIL  UpdaterTest | only a greater version code is an update
      java.lang.AssertionError: the same build expected null, but was:<AppBuild(versionCode=12, versionName=0.1.12+4ea73ca, sha=4ea73ca1b2c3d4e5f6
FAIL  UpdaterTest | an apk of the wrong size is refused and never installed
      java.lang.ClassCastException: class dev.burooj.cockpitradio.update.UpdateState$Updated cannot be cast to class dev.burooj.cockpitradio.updat
pass  UpdaterTest | a full disk is said plainly
```

4 failed of 22.
