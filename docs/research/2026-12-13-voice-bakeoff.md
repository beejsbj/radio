# Voice engine bake-off: Kokoro against Supertonic on the S23+ (T-212)

**Status: the timing is measured; the listening is not done.** Nothing here judges how either engine *sounds*. That is Burooj's, from the samples listed below.

**The result in one paragraph.** On the S23+ with the phone **locked**, both engines were about six times slower than real time. Kokoro's median time to first audio was **10.4 s** (p90 20.3 s) and Supertonic's **17.5 s** (p90 17.6 s). Kokoro is the default, because its median is 7 s lower and its fastest first buffer came in at 1.6 s against Supertonic's 13.0 s. Supertonic wins p90 by 2.7 s, which is not enough to change the call. **Neither number is usable for a conversation**, and the cause looks like Android, not the engines: while the phone is locked, Radio's process is confined to the three little CPU cores. The decision is provisional until the same run is repeated with the screen on (recipe at the end).

## What was measured

- **Time to first audio:** from the call to `SpeechPipeline.synthesizeStreaming` to the first audio buffer its callback receives, in milliseconds. This is the path a call speaks through (`VoiceFront.speak`). Audio is rendered to a buffer and thrown away; nothing is played, and media volume was 0 throughout.
- **Replies:** the same ten (`BenchmarkReplies.kt`), one to three sentences, 38 to 151 characters, in the voice each engine uses by default. Voice does not change the timing.
- **Runs:** 2 rounds. Each round loads each engine's pipeline afresh, speaks one throw-away line, then speaks the ten replies once. So 20 samples per engine. Engines alternate (Kokoro, Supertonic, Kokoro, Supertonic) so neither always runs on a colder or warmer phone.
- **Phone:** Samsung SM-S916W (S23+), Android 17, 63% battery on battery power, thermal status 0 (none) throughout, **screen off and keyguard showing** (`isKeyguardShowing=true`, never woken), Wi-Fi, started by `am start-foreground-service` to a debug-only foreground service (`VoiceBenchmarkService`, wake lock held). The phone was in its normal state: its usual apps running, about 7.1 of 7.2 GB RAM used and 5 to 6 GB of swap in use.
- **Build:** debug APK built from commit `2378e02` (`radio-debug-2378e02.apk` on bjslab). Raw data: `docs/proof/T-212/run2/` (`results.json`, `samples.jsonl`, the run's log).

Median is the middle sample. p90 is the nearest rank (the 18th of 20). Both are computed by `app/proof/bakeoff-table.py`, with the same arithmetic as `TimingStats.kt`, which has its own tests.

## Table (locked phone, 20 samples per engine)

device: samsung SM-S916W (Android 17), 2 rounds, 10 replies

| Engine | Samples | Median first audio (ms) | p90 first audio (ms) | Fastest | Slowest | Median total (ms) | Median audio (ms) | Real-time factor | Median chunks |
|---|---|---|---|---|---|---|---|---|---|
| kokoro | 20 | 10366 | 20317 | 1616 | 20666 | 55055 | 8288 | 6.04 | 5 |
| supertonic | 20 | 17488 | 17559 | 13046 | 17897 | 35003 | 6255 | 5.66 | 3 |

Per reply, median first audio (ms):

| Reply | kokoro | supertonic |
|---|---|---|
| 1. Done. I moved the dentist to Thursday. | 5844 | 13642 |
| 2. You have three things today: the dentist at ten, a delivery … | 7442 | 13539 |
| 3. Rain is due around four, so you might want to take the earli… | 20315 | 15487 |
| 4. That recipe takes about twenty minutes. Start by dicing the … | 10306 | 17636 |
| 5. I've saved that as a journal entry. Want me to read back wha… | 10291 | 17505 |
| 6. Good news, the build passed. I opened the pull request and l… | 10372 | 17523 |
| 7. Your eating out budget is nearly spent. You're at ninety two… | 20604 | 17505 |
| 8. I couldn't find that book in your library, but I did find tw… | 11530 | 17505 |
| 9. Sure, no rush. When you're ready, tell me which task to star… | 10156 | 17491 |
| 10. Heads up, your legs were sore after Tuesday's shift, so I ke… | 10856 | 15305 |

Start of a call (pipeline load, then the first request), median over rounds (ms):

| Engine | Load models | First request after load |
|---|---|---|
| kokoro | 9604 | 6017 |
| supertonic | 5814 | 16212 |

"Real-time factor" is the time to render a whole reply divided by its audio length: 1.0 would keep up with speech, 6 means six seconds of waiting per second of speech.

First audio in sorted order, in seconds (the shape matters more than the median):

- Kokoro: 1.6, 4.4, 10.1 ×4, 10.2 ×2, 10.3 ×3, 10.4, 10.5 ×3, 11.4, 12.8, 20.3 ×2, 20.5, 20.7
- Supertonic: 13.0, 13.1 ×3, 14.0, 14.2, 17.5 ×12, 17.6, 17.8, 17.9

## Why both are this slow: the phone was locked

While the phone is locked, Radio's process runs in cpuset `/moderate`, then `/background`, with `Cpus_allowed_list: 0-2`: the three little cores, even though the service is a foreground service (`docs/proof/T-212/cpu-placement-while-locked-1.txt` and `-2.txt`). The process's busiest thread sat at 70 to 100% of one little core. The evidence that this, and not the engines, is what makes them slow:

- In a short diagnostic run (1 round, 3 replies, `docs/proof/T-212/diag/`), Kokoro's first reply reached its first buffer in **1.6 s** but needed 16 s in all for 4.4 s of audio: it ran fast for about two seconds after the service started, then slowed. Its next replies took 10 s and 20 s to a first buffer. In the table's run, later requests clustered near 10 s and 20 s.
- Supertonic's four graphs have a fixed shape, so each window costs the same whatever the text: **17.5 s** at this speed, in 12 of 20 samples. The two-chunk replies took twice that.
- Thermals never rose above 0, and the CPU clocks were high, so it was not heat.

This matters beyond the bake-off. Burooj will use Radio with the screen off in a car. Whether a *call*, which also plays audio and holds the microphone, is confined the same way is **not known**; I could not test it, because a call needs the screen. If it is, neither engine will do, and the fix is not a different engine but getting Radio's process out of the background cpuset (an audible `AudioTrack`, a visible activity, or Samsung's "Never sleeping apps" list, which spec "System integration" already plans for). Run a real call with the screen off and listen to the gap before trusting either number.

## The decision

Kokoro stays the default (`VoiceEngine.Default`). Reasons, from the table:

1. Median time to first audio: 10.4 s against 17.5 s.
2. Fastest first buffer: 1.6 s against 13.0 s. Kokoro hands back audio in chunks (3 to 5 a reply), so the first buffer can arrive long before the reply is rendered; Supertonic's cost per window is fixed and its first buffer needs a whole window.
3. Cost of switching: it is already the default, already downloaded on the phone, and has nine distinct English voices to Supertonic's ten styles. Supertonic adds about 400 MB of models (and, from the SDK's code, a second copy of the speech-recognition models, because it keeps one model folder per engine pairing; not measured).

**The ranking may flip with the screen on.** This is 2 rounds and 20 samples per engine, taken on a phone whose process was confined to the little cores, and Kokoro's samples fall in two clusters (about 10 s and about 20 s; its second model load took 15.3 s against 3.9 s in the first). Kokoro's lead comes partly from handing back small chunks while starved of CPU. soniqo reports the opposite order on the same chip awake (a Galaxy S23 Ultra, recorded in `2026-12-13-scouts.md`): real-time factor **0.34 for Supertonic 3, with about 1.1 s to first audio, against 0.75 to 0.88 for Kokoro's short-turn graph**. So "Kokoro is the default" is the unchanged-behaviour choice while the question is open, not a finding that it is faster. Before T-212 is called decided, run the screen-on recipe at the end of this note (minutes, if the engines are fast) and listen.

Against it: Supertonic wins the p90 (17.6 s against 20.3 s) because it is steady, and a steady 17 s is a more predictable failure than Kokoro's 1.6 to 20 s. If the screen-on run shows both engines fast, this should be re-decided on listening alone.

## Supertonic: licence, size, runtime (checked 2026-12-13)

- **Licence:** the code is MIT. The model weights are **BigScience Open RAIL-M** (`license: openrail` on `Supertone/supertonic-3`, and on soniqo's LiteRT export, which is a derivative). Open RAIL-M allows commercial use and redistribution, and carries use-based restrictions that must be passed on. It is not a non-commercial licence, so ADR 0003 does not rule it out. Anyone shipping Radio beyond Burooj should read its use restrictions first.
- **Upstream is archived.** `supertone-inc/supertonic` is archived on GitHub (last push 2026-09-09: "Development and support have ended"); the weights moved to a `supertone-oss-archive` namespace. A fixed on-device model does not need updates, but nothing will be fixed.
- **Release:** Supertonic 3 (31 languages, 44.1 kHz, voice styles `F1` to `F5` and `M1` to `M5`, flow matching, no phoneme dictionary). The Android build used is soniqo's first-party LiteRT export `soniqo/Supertonic-3-LiteRT` (updated 2026-08-30), run by speech-core inside the SDK we already copy (v0.0.29, Apache-2.0, LiteRT with XNNPACK on the CPU, arm64 only).
- **Size:** four graphs, 396.8 MB (duration predictor 3.6, text encoder 35.8, vector estimator 255.9, vocoder 101.5), plus about 2.9 MB of voice styles. The SDK can also fetch a second, longer window (+357 MB) that Radio does not use. The download is pinned to commit `5bca7922…` of that repository, each file checked against its SHA-256 and a size floor, and a Supertonic call's metered-network prompt states about 555 MB (the 400 MB of Supertonic plus 155 MB of speech-recognition models in its own folder). Nothing downloads unless a call is set to speak with Supertonic. Kokoro: 82M parameters, about 155 MB of weights.
- **Shape limits:** the graphs take at most 128 text tokens and about 4.5 s of audio per window, so a long reply is split and costs one window per piece.

## Voices

Each bot's voice is in the plugin's configuration and arrives in the bot list (`voice: {kokoro, supertonic}`; `plugin/cockpit/voices.py`). These are **provisional**, chosen from each bot's profile and the voice's name and gender before anyone listened, and no two bots share a voice within an engine. For Supertonic I know nothing about the voices beyond `F` or `M`; the picks there are the weakest.

| Bot | Kokoro | Supertonic |
|---|---|---|
| hermes | `af_heart` | `F1` |
| otto | `am_michael` | `M1` |
| rose | `af_nicole` | `F2` |
| cook | `af_bella` | `F3` |
| coach | `am_adam` | `M2` |
| klaw | `bm_george` | `M3` |
| accountant | `bf_emma` | `F4` |
| librarian | `af_sky` | `F5` |
| burooj-inc | `af_alloy` | `M4` |

Kokoro's bundle has only three English male voices (`am_adam`, `am_michael`, `bm_george`), and Otto, Coach and Klaw hold them. Burooj Inc is a manager and wants a firm voice apart from Otto's, so on Kokoro it gets the crisp, female `af_alloy` rather than share a voice; on Supertonic it gets the male `M4`. Swap it by configuration if that sounds wrong when you listen.

Kokoro's English voices beyond `af_heart` are not in the SDK's download; the app fetches them (`VoiceAssets`). All nine were rendered in the run below, so they load.

**To change a pick,** edit `platforms.cockpit.extra.voices` in `~/.hermes/config.yaml` on bjslab and restart the gateway (see `docs/dev.md`, "Voices"), or edit `PROVISIONAL` and merge.

## The morning's job (`proof: human`)

**Listen and pick.** One sample per bot per engine, generated speech about made-up errands (not anyone's voice), rendered inside the app, never through the speaker. The text is the same in both engines for a bot:

- On bjslab: `/home/admin/cockpit-radio-proof/T-212/samples/` (`<engine>-<bot>-<voice>.wav`, 18 files, 6.5 MB). Checksums: `docs/proof/T-212/samples/SHA256SUMS`.
- Copy to the Mac: `scp -r bjslab:/home/admin/cockpit-radio-proof/T-212/samples ~/Downloads/radio-samples`.

Judge: can you tell Otto from Rose by ear; which engine sounds better at all; which voice suits each bot. Say the picks and the plugin config is a one-line change each.

**Repeat the timing with the screen on.** Unlock the phone, keep media volume at 0, leave the screen on, then on bjslab:

```sh
cd <a checkout of this branch>
python3 app/proof/make-sample-spec.py > /tmp/samples.json
BAKEOFF_AWAKE=1 flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/proof/bakeoff-locked-proof.sh /home/admin/cockpit-radio-proof/T-212/radio-debug-2378e02.apk /tmp/samples.json out-awake 2 10
python3 app/proof/bakeoff-table.py out-awake/results.json
```

That is about 30 minutes if the engines are still slow, and a couple of minutes if they are not, which would itself answer the question above.

## What this did not check

- How either engine **sounds**.
- Timing with the screen on, or inside a real call.
- More than 20 samples per engine on one phone on one evening. Kokoro's two clusters (about 10 s and about 20 s) suggest the little-core speed varied; more rounds would tighten it.
- Time from the end of Burooj's turn to the first spoken word: it adds the bot's own reply time, which is not an engine property.
- A real call on the rebased build: the engine choice reaching a call (`--es engine supertonic` on the start-call intent) is covered by unit tests only, not run on the phone (a call needs the microphone, which was not exercised while the phone was locked).
- Supertonic's `<laugh>` and similar expression tags, and its other 30 languages.

## Sanity run on the final build

After the rebase onto `main`, the final debug APK (sha256 `0541d3b9…a6fdf`, head `e768294`) ran a short benchmark on the locked phone (1 round, 2 replies per engine, volume 0): Kokoro first audio 1,610 and 1,714 ms, Supertonic 17,524 and 17,563 ms. It agrees with the earlier run, and Kokoro was again fast early in the run. Files: `docs/proof/T-212/final/run-final-apk/`.

## The ten replies

1. Done. I moved the dentist to Thursday.
2. You have three things today: the dentist at ten, a delivery shift at two, and groceries on the way home.
3. Rain is due around four, so you might want to take the earlier slot for your run.
4. That recipe takes about twenty minutes. Start by dicing the onions while the oil heats.
5. I've saved that as a journal entry. Want me to read back what you wrote on Monday?
6. Good news, the build passed. I opened the pull request and left it for your review.
7. Your eating out budget is nearly spent. You're at ninety two dollars of a hundred this month.
8. I couldn't find that book in your library, but I did find two others by the same author. Should I fetch one?
9. Sure, no rush. When you're ready, tell me which task to start on, and I'll pull up the details.
10. Heads up, your legs were sore after Tuesday's shift, so I kept today's session short. Ten minutes of stretching, then a slow walk if you feel up to it.
