# T-266 · Starting a call during an update

The updater can download and copy while a call starts. Once it reserves the final install, all call starts go through the same refusal until the installer returns. A sealed Radio session that survives cancellation or a process restart also prevents the call runtime from starting.

## Synthetic checks

Run from the repository root on the Android build host through the shared queue.

```sh
cockpit resources run --profile local-small -- app/build.sh :app:compileDebugUnitTestKotlin
cockpit resources run --profile local-small -- app/build.sh :app:testDebugUnitTest \
  --tests '*InstallDuringCallTest' --tests '*CallsActiveTest' --tests '*UpdaterTest' \
  --tests '*CallServiceTest' --tests '*CallServiceCallAudioTest' --tests '*StartEntryPointsTest'
```

- In `InstallDuringCallTest`, a fake installer passes the final check, requests confirmation and holds the result. A real Robolectric service start must stop itself, leave no active call and show “Radio is updating. Try calling again when it finishes.” Declining or cancelling lets a fresh start reach the voice lookup. The lookup is a suspended fake.
- With notifications off, the tile stays in front while the service posts the refusal. An accepted assistant shortcut goes away before the voice lookup returns. A missing service response cannot leave a transparent activity on top indefinitely.
- The same test class models a sealed self-install in Robolectric without a process hold. The service must refuse that start too.
- `CallsActiveTest` exercises a call winning just before reservation and overlapping cleanup after a retry. `UpdaterTest` exercises a call starting during the copy. The install waits and then commits once.

## Human phone check still required

Only in a separately approved device window coordinated by the Direct owner, with a build containing this change and a newer compatible test update.

1. Start the in-app update with no call active. Wait for Android to request confirmation. If the installer finishes silently, record the case as untested.
2. With notifications off for Radio, while confirmation is pending, use the call tile once. Check that Radio explains why it cannot start a call. There should be no persistent call notification or call audio.
3. Decline installation. Restore the previous notification setting if you changed it for this check. Verify that Radio reports cancellation and leaves no pending call. For the positive call check, use only an authorized synthetic call fixture after the installer has finished.

Record just pass, fail or untested for each step. Keep private screens, messages, identifiers and audio out of the proof. This check does not establish a successful in-app upgrade or data retention under T-235.
