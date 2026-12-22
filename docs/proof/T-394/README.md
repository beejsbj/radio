# Private Feel marks and one follow-up

This is a synthetic exercise for T-394, T-362 and the feedback part of T-344. No phone, provider call, private store, real audio or customer text is needed. The first Otto call on T-314 remains independent.

## Try the flow

1. During a Direct or Live call, say “Radio, that felt off”. The reply can carry on. In an enrolled hands-free call, say “you keep cutting me off” during Otto’s reply to give yourself room now. You can also address Otto by name. It does not cancel a task. Both paths mark timing and settings only.
2. Optional, in the same verified call, say “include what we just said” as a separate request within 30 seconds of one mark. The phone offers only the eligible turn, online. Check the result on the call screen or in Feel. Another mark starts private again. [Eligibility and retention](../../feedback-intake.md) cover missing context, old versions and lost answers.
3. For a positive example tap **Felt good** once after the call. There is no form. Open Feel to see whether the last mark or rating is pending, received or unconfirmed. With the app closed, reopen within 24 hours to resume pending delivery.

## From a moment to a repeatable check

The plugin test `test_a_metadata_only_mark_joins_the_wait_it_was_about_without_any_words_and_files_nothing` creates a temporary store with one synthetic call and marker `fb_mark_0394`. It runs the existing grouped report twice, checks the JSON and checks that the files have not changed. The report joins the mark to the first turn under the same settings.

| Calls | Marks | Words kept | Wait to first answer audio | Playback stalls |
|---|---|---|---|---|
| 1 | 1 | 0 | 6,870 ms from speech end | 1 lasting 1,500 ms |

That mark falls during playback. The numbers alone cannot tell us what bothered the caller. In this exercise a separate synthetic observation says the same moment was classified differently depending on whether the transcript or the keyword hit arrived first. [The grouping procedure](../../feedback-grouping.md) leads to the existing timing issue T-362. No new ticket is needed.

`PrivateFeelTest.transcriptBeforeSpotterUsesHitOnce` checks for one mark at the hit at 2,650 ms. The original engine used the transcript time of 2,550 ms. `WaitTimelineTest.transcriptThenHitAcrossFirstAudioPlacesOneMarkInPlayback` puts the transcript at 8,550 ms, first audio at 8,870 ms, then the hit at 9,000 ms. Only the last event places the mark in playback. T-310 still measures the wait to answer audio separately from a cue.

**Example reply in the same conversation, after the fix is available**

> Radio now uses the keyword hit when it arrives a little late. Did the mark land in the right part of the reply this time?

A plain answer is enough. Nothing sends this message, files a ticket or schedules another check. A wrong action or private disclosure gets attention the first time.

## Repeat with synthetic data

From the repository root on a configured build host, run the following jobs in sequence through the shared queue. Include the root notices and glossary in any source archive. The plugin tests use temporary directories. Do not point the report at a private store. The [test process settings](isolated-tests.gradle) keep the app suite in the shared slot's 2 GiB limit by starting a fresh JVM every 12 classes.

```sh
cockpit resources run --profile local-small -- plugin/test.sh --tb=short
init="$PWD/docs/proof/T-394/isolated-tests.gradle"
cockpit resources run --profile local-small -- app/build.sh --init-script "$init" :call:test :speech:testDebugUnitTest :app:compileDebugUnitTestKotlin --continue
cockpit resources run --profile local-small -- app/build.sh --init-script "$init" :app:testDebugUnitTest --continue
```

- `PrivateFeelTest`, `FeelTimelineTest` and `WaitTimelineTest` drive synthetic speech events through the engine. They cover both modes, attribution, negative cases, an offline complaint, duplicate callbacks, late hits and end-of-call flushing.
- `FeedbackWordsTest` and `LiveSessionTest` exercise selection before and after Live playback drains. The latter uses a scripted local WebSocket and fake player. No provider is contacted.
- `CallFeedbackTest`, `FeedbackCodecTest` and the plugin tests cover the wire contract, a marker already received, old app and plugin versions, conflicting or missing acknowledgements and the separate words request.
- `FeedbackQueueCodecTest` and `FeedbackOutboxTest` inspect synthetic queue files and logs. A virtual clock drives long outages. A new outbox and scope reopen the same directory to model process death. This is not a device kill test.
- `FeelScreenTest` exercises one-tap ratings and visible delivery status with Robolectric.

## What the checks distinguish

- In the original engine, both mark actions carried recent words. In the first private version, only a complaint naming Otto stopped playback. In the synthetic Direct replay “you keep cutting me off” produced no stop at 7,550 ms. The regression checks the stop on that very speech event and a single metadata mark. The task continues. A bystander speaking over the same reply cannot trigger either action.
- `PrivateFeelTest.liveMarkBeforePlaybackDrainsOnlyRequestsThePlayingTurnOnOptIn` withholds the completed Live line, as the real player does until the audio drains. The two runs differ only in the explicit request. Without it, the mark triggers no request for words. With it, the request must name the playing Live turn. The selection and player tests separately check whether matching words were available before the mark.
- The disconnect test takes both modes offline for two virtual minutes with a complaint and a positive rating in each. After reconnect, the fake intake accepts all four submissions and loses all four acknowledgements. The app still shows four pending. A fresh process scope and outbox must confirm the same four ids without creating a fifth record. The pending files must have no transcript key.
- The timing tests include the Direct cues `who_for` and `repeat_request`. An unknown cue still fails validation.

These scripted checks cannot establish microphone accuracy, an Android process kill, installation or delivery over a real network. Phone verification and human acceptance remain separate.
