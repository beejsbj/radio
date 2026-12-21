# T-312 · Enrolled hands-free calls in Direct

A usable voice print is required. Without one, asides and other voices can go through.
Push-to-talk relies on the press. There is no admission switch.
Run these synthetic checks from `app` through the resource queue.

```sh
./gradlew :call:test
./gradlew :app:testDebugUnitTest --tests '*AsideBoundaryTest' --tests '*EnrolledDirectTest' \
  --tests '*CueCacheTest' --tests '*DebugCueEventsTest' --tests '*CallFeedbackTest' \
  --tests '*LargeTextTest' --tests '*FeelSurfacesScreenshotTest.the Feel page*'
```

- `AsideTimelineTest` and `AsideBoundaryTest` check that an aside starts no tool, answers no
  approval, displaces no work and reaches no bot history or feedback, even after reconnect.
  The same named request acts once. A judge question can contain the transcript even with
  the chain off. A positive judge verdict can be wrong.
- `EnrolledDirectTest` starts through the app. Each question has four seconds
  once asked. With no authority, even the first timeout or End cannot dispatch it.
  A settings refresh cannot weaken this. Unanswered Live speech transfers only with an
  address, a single clear claim or a matching positive verdict. An unanswered guess stays out of
  Direct feedback. Earlier Live transmission and transcript entries cannot be withdrawn.
- `MixedClaimTimelineTest`, `SpeechTimeAdmissionTest` and `SpeechExpiryControlTest` cover
  one claim spoken within ten seconds, even if recognition arrives late. Overlapping
  holds require a named restatement even after partial expiry. Playback Stop retires
  earlier unsent speech, including a pending verdict. New speech remains eligible.
- `FastBusyAdmissionTimelineTest` covers the raw engine control. A sent line cannot make
  itself busy. The app never selects that combination for enrolled Direct calls.
- Inspect Talking and Mode help in the light and dark Feel renders at 1× and 1.3× in
  `app/app/build/screenshots/T-292`. Check large text at 2×. Synthetic renders and fake
  speech do not establish locked Bluetooth behavior, provider timing or a release.

[Earlier proof, eight raw result logs and mutation checks at a3ee6d6e](https://github.com/beejsbj/radio/tree/a3ee6d6ee924e8c8c4bae8dc4a90f1e7b29af4cb/docs/proof/T-312)
describe that earlier build only.
